using System.Net;
using System.Net.Sockets;
using System.IO.Pipes;
using BtFileSync.Core.Protocol;
using BtFileSync.Core.Security;
using BtFileSync.Core.Transport;
using BtFileSync.Core.Updater;
using Xunit;

namespace BtFileSync.Tests;

public sealed class BtFsCoreTests
{
    [Fact]
    public async Task Frame_Roundtrip_PreservesHeaderAndBinaryPayload()
    {
        var payload = new byte[] { 1, 2, 3, 254, 255 };
        var frame = BtFsFrame.Create(BtFsMessageType.DataChunk, 42, new DataChunkPayload("t-1", 1024), payload);
        var bytes = frame.ToBytes();

        await using var ms = new MemoryStream(bytes);
        var decoded = await BtFsFrame.ReadAsync(ms);

        Assert.NotNull(decoded);
        Assert.Equal(BtFsMessageType.DataChunk, decoded.Type);
        Assert.Equal(42u, decoded.ReqId);
        Assert.Equal(payload, decoded.Payload);
        var meta = decoded.DeserializeHeader<DataChunkPayload>();
        Assert.NotNull(meta);
        Assert.Equal("t-1", meta.TransferId);
        Assert.Equal(1024L, meta.Offset);
    }

    [Fact]
    public void SandboxPathResolver_BlocksPathTraversalOutsideRoot()
    {
        var root = Path.Combine(Path.GetTempPath(), "btfs_test_root_" + Guid.NewGuid().ToString("N"));
        var resolver = new SandboxPathResolver(new[] { new RootEntry("r1", "Shared", root) });

        var inside = resolver.ResolveAllowedPath(Path.Combine(root, "sub", "a.txt"));
        Assert.StartsWith(Path.GetFullPath(root), inside, StringComparison.OrdinalIgnoreCase);

        Assert.Throws<UnauthorizedAccessException>(() =>
            resolver.ResolveAllowedPath(Path.Combine(root, "..", "outside.txt")));

        var extraRoot = Path.Combine(Path.GetTempPath(), "btfs_test_extra_" + Guid.NewGuid().ToString("N"));
        resolver.UpdateRoots(new[]
        {
            new RootEntry("r1", "Shared", root),
            new RootEntry("r2", "Extra", extraRoot),
        });
        var insideExtra = resolver.ResolveAllowedPath(Path.Combine(extraRoot, "file.hwp"));
        Assert.StartsWith(Path.GetFullPath(extraRoot), insideExtra, StringComparison.OrdinalIgnoreCase);
    }

    [Fact]
    public async Task Session_SupportsBidirectionalListUploadDownloadMoveAndDelete()
    {
        var dirA = Path.Combine(Path.GetTempPath(), "btfs_a_" + Guid.NewGuid().ToString("N"));
        var dirB = Path.Combine(Path.GetTempPath(), "btfs_b_" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dirA);
        Directory.CreateDirectory(dirB);

        try
        {
            var sampleA = Path.Combine(dirA, "hello_한글.bin");
            var contentA = new byte[150_000];
            Random.Shared.NextBytes(contentA);
            await File.WriteAllBytesAsync(sampleA, contentA);

            var pipeName1 = "btfs_p1_" + Guid.NewGuid().ToString("N");
            var pipeName2 = "btfs_p2_" + Guid.NewGuid().ToString("N");

            using var s1Out = new NamedPipeServerStream(pipeName1, PipeDirection.Out, 1, PipeTransmissionMode.Byte, PipeOptions.Asynchronous);
            using var s1In = new NamedPipeServerStream(pipeName2, PipeDirection.In, 1, PipeTransmissionMode.Byte, PipeOptions.Asynchronous);
            using var c1In = new NamedPipeClientStream(".", pipeName1, PipeDirection.In, PipeOptions.Asynchronous);
            using var c1Out = new NamedPipeClientStream(".", pipeName2, PipeDirection.Out, PipeOptions.Asynchronous);

            await Task.WhenAll(s1Out.WaitForConnectionAsync(), s1In.WaitForConnectionAsync(), c1In.ConnectAsync(), c1Out.ConnectAsync());

            await using var streamA = new DuplexStream(s1In, s1Out);
            await using var streamB = new DuplexStream(c1In, c1Out);

            await using var sessionA = new BtFsSession(streamA, new SandboxPathResolver(new[] { new RootEntry("a", "PC-A", dirA) }), "PC-A");
            await using var sessionB = new BtFsSession(streamB, new SandboxPathResolver(new[] { new RootEntry("b", "Android-B", dirB) }), "Android-B");

            var ack = await sessionA.HandshakeAsync();
            Assert.Equal("Android-B", ack.DeviceName);
            Assert.Single(ack.Roots);

            // 1. Upload A -> B (copy)
            var destOnB = Path.Combine(dirB, "uploaded.bin");
            var verify = await sessionA.UploadFileAsync(sampleA, destOnB, overwrite: "overwrite", deleteLocalOnSuccess: false);
            Assert.True(verify.Ok);
            Assert.Equal(contentA, await File.ReadAllBytesAsync(destOnB));

            // 2. List B from A
            var listB = await sessionA.ListRemoteAsync(dirB);
            Assert.True(listB.Ok);
            Assert.Contains(listB.Entries, e => e.Name == "uploaded.bin" && e.Size == contentA.Length);

            // 3. Download B -> A (move = delete remote on success)
            var destBackOnA = Path.Combine(dirA, "moved_back.bin");
            var downloadedPath = await sessionA.DownloadFileAsync(destOnB, destBackOnA, overwrite: "overwrite", deleteRemoteOnSuccess: true);
            Assert.Equal(contentA, await File.ReadAllBytesAsync(downloadedPath));
            Assert.False(File.Exists(destOnB));

            // 4. Mkdir + Rename on B from A
            var subDirB = Path.Combine(dirB, "NewFolder");
            Assert.True((await sessionA.MakeRemoteDirectoryAsync(subDirB)).Ok);
            Assert.True(Directory.Exists(subDirB));
            Assert.True((await sessionA.RenameRemoteAsync(subDirB, "RenamedFolder")).Ok);
            Assert.True(Directory.Exists(Path.Combine(dirB, "RenamedFolder")));
        }
        finally
        {
            if (Directory.Exists(dirA)) Directory.Delete(dirA, true);
            if (Directory.Exists(dirB)) Directory.Delete(dirB, true);
        }
    }

    [Fact]
    public async Task Session_DownloadsManySmallFilesOverFastTcp()
    {
        var dirA = Directory.CreateTempSubdirectory("btfs_tcp_a_").FullName;
        var dirB = Directory.CreateTempSubdirectory("btfs_tcp_b_").FullName;
        var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        try
        {
            using var client = new TcpClient();
            var accept = listener.AcceptTcpClientAsync();
            await client.ConnectAsync((IPEndPoint)listener.LocalEndpoint);
            using var server = await accept;

            await using var sessionA = new BtFsSession(client.GetStream(), new SandboxPathResolver(new[] { new RootEntry("a", "A", dirA) }), "A");
            await using var sessionB = new BtFsSession(server.GetStream(), new SandboxPathResolver(new[] { new RootEntry("b", "B", dirB) }), "B");

            var source = Path.Combine(dirB, "small.bin");
            var content = new byte[100];
            Random.Shared.NextBytes(content);
            await File.WriteAllBytesAsync(source, content);

            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(30));
            for (var i = 0; i < 300; i++)
            {
                var path = await sessionA.DownloadFileAsync(source, Path.Combine(dirA, $"{i}.bin"), ct: timeout.Token);
                Assert.Equal(content, await File.ReadAllBytesAsync(path));
            }

            await Assert.ThrowsAsync<IOException>(() => sessionA.DownloadFileAsync(Path.Combine(dirB, "none.bin"), Path.Combine(dirA, "none.bin"), ct: timeout.Token));
            Assert.False(File.Exists(Path.Combine(dirA, "none.bin.btpart")));
        }
        finally
        {
            listener.Stop();
            Directory.Delete(dirA, true);
            Directory.Delete(dirB, true);
        }
    }

    [Fact]
    public void VersionCompare_WorksCorrectly()
    {
        Assert.True(GitHubUpdater.CompareVersions("v1.0.2", "1.0.1") > 0);
        Assert.Equal(0, GitHubUpdater.CompareVersions("1.0.0", "v1.0.0"));
        Assert.True(GitHubUpdater.CompareVersions("1.0.0", "1.1.0") < 0);
    }

    private sealed class DuplexStream(Stream reader, Stream writer) : Stream
    {
        public override bool CanRead => true;
        public override bool CanSeek => false;
        public override bool CanWrite => true;
        public override long Length => throw new NotSupportedException();
        public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
        public override void Flush() => writer.Flush();
        public override Task FlushAsync(CancellationToken ct) => writer.FlushAsync(ct);
        public override int Read(byte[] buffer, int offset, int count) => reader.Read(buffer, offset, count);
        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default) => reader.ReadAsync(buffer, ct);
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => writer.Write(buffer, offset, count);
        public override ValueTask WriteAsync(ReadOnlyMemory<byte> buffer, CancellationToken ct = default) => writer.WriteAsync(buffer, ct);
        protected override void Dispose(bool disposing)
        {
            if (disposing) { reader.Dispose(); writer.Dispose(); }
            base.Dispose(disposing);
        }
    }
}

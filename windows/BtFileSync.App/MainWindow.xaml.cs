using System.Collections.ObjectModel;
using System.Diagnostics;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using BtFileSync.App.Models;
using BtFileSync.App.Services;
using BtFileSync.Core.Protocol;
using BtFileSync.Core.Security;
using BtFileSync.Core.Transport;
using BtFileSync.Core.Updater;
using Microsoft.Win32;

namespace BtFileSync.App;

public sealed record FileRowItem(string Name, string FullPath, bool IsDir, long Size, string ModifiedUtc)
{
    public string DisplayName => IsDir ? $"📁 {Name}" : $"📄 {Name}";
    public string DisplaySize => IsDir ? "<폴더>" : FormatSize(Size);
    public string DisplayModified => DateTime.TryParse(ModifiedUtc, out var dt) ? dt.ToLocalTime().ToString("yyyy-MM-dd HH:mm") : ModifiedUtc;

    private static string FormatSize(long bytes)
    {
        if (bytes < 1024) return $"{bytes} B";
        if (bytes < 1024 * 1024) return $"{bytes / 1024.0:F1} KB";
        if (bytes < 1024L * 1024 * 1024) return $"{bytes / (1024.0 * 1024):F1} MB";
        return $"{bytes / (1024.0 * 1024 * 1024):F2} GB";
    }
}

public sealed record PeerDisplayItem(BluetoothPeerInfo Peer)
{
    public string DisplayLabel => Peer.HasBtFileSyncService
        ? $"● {Peer.Name} (BtFileSync)"
        : Peer.IsPaired ? $"○ {Peer.Name} (페어링됨)" : $"◌ {Peer.Name} (새 기기)";
}

public partial class MainWindow : Window
{
    private readonly AppConfig _config;
    private SandboxPathResolver _localSandbox;
    private readonly WinRtBluetoothService _bt = new();
    private readonly WifiDirectService _wifi = new();
    private readonly GitHubUpdater _updater = new();

    private readonly ObservableCollection<PeerDisplayItem> _peers = new();
    private readonly ObservableCollection<FileRowItem> _localItems = new();
    private readonly ObservableCollection<FileRowItem> _remoteItems = new();

    private string _currentLocalPath = string.Empty;
    private string _currentRemotePath = string.Empty;
    private List<RootEntry> _remoteRoots = new();
    private CancellationTokenSource? _transferCts;
    private bool _localCollapsed;
    private bool _remoteCollapsed;
    private Point _localDragStart;
    private Point _remoteDragStart;
    private bool _localPointerDown;
    private bool _remotePointerDown;

    public MainWindow()
    {
        InitializeComponent();
        _config = AppConfig.Load();
        _localSandbox = new SandboxPathResolver(_config.ToRootEntries());

        PeerCombo.ItemsSource = _peers;
        LocalListView.ItemsSource = _localItems;
        RemoteListView.ItemsSource = _remoteItems;
        LocalDeviceBadge.Text = $"내 기기: {_config.DeviceName} (v{BtFsConstants.AppVersion})";

        _bt.DiscoveredPeer += peer => Dispatcher.Invoke(() =>
        {
            if (_peers.All(p => p.Peer.Id != peer.Id))
                _peers.Add(new PeerDisplayItem(peer));
        });

        _bt.SessionConnected += (session, peer) => Dispatcher.Invoke(async () =>
        {
            AttachSession(session);
            await OnConnectedAsync(session, peer);
        });

        _bt.SessionDisconnected += reason => Dispatcher.Invoke(() => OnDisconnected(reason));

        _wifi.Disconnected += reason => Dispatcher.Invoke(() =>
        {
            WifiBtn.Content = "Wi-Fi 고속";
            SetStatus(reason);
        });

        Loaded += async (_, _) => await InitializeAsync();
        Closing += async (_, _) =>
        {
            PowerKeepAwake.AllowSleep();
            await _wifi.StopAsync();
            await _bt.DisposeAsync();
        };
    }

    private async Task InitializeAsync()
    {
        BindLocalRoots();
        if (_config.AutoListenOnStartup)
        {
            await StartListeningSafeAsync();
        }
        await RefreshDevicesAsync();
    }

    private void BindLocalRoots()
    {
        var roots = _localSandbox.Roots.ToList();
        LocalRootCombo.ItemsSource = roots;
        if (roots.Count > 0)
        {
            LocalRootCombo.SelectedIndex = 0;
            LoadLocalDirectory(roots[0].Path);
        }
    }

    private async Task StartListeningSafeAsync()
    {
        try
        {
            await _bt.StartListeningAsync(_localSandbox, _config.DeviceName);
            ListenToggle.IsChecked = true;
            SetStatus("수신 대기 중 (다른 PC/Android에서 연결 가능)");
        }
        catch (Exception ex)
        {
            ListenToggle.IsChecked = false;
            SetStatus($"수신 대기 시작 실패: {ex.Message}");
        }
    }

    private async void ListenToggle_Changed(object sender, RoutedEventArgs e)
    {
        if (!IsLoaded) return;
        if (ListenToggle.IsChecked == true)
        {
            await StartListeningSafeAsync();
        }
        else
        {
            _bt.StopListening();
            SetStatus("수신 대기 꺼짐");
        }
    }

    private async void RefreshDevices_Click(object sender, RoutedEventArgs e) => await RefreshDevicesAsync();

    private async Task RefreshDevicesAsync()
    {
        RefreshDevicesBtn.IsEnabled = false;
        SetStatus("페어링 및 주변 블루투스 기기 검색 중...");
        try
        {
            var paired = await _bt.GetPairedDevicesAsync();
            _peers.Clear();
            foreach (var p in paired)
                _peers.Add(new PeerDisplayItem(p));

            if (_peers.Count > 0)
                PeerCombo.SelectedIndex = 0;

            _bt.StartDiscovery();
            SetStatus($"페어링된 기기 {paired.Count}개 조회 완료 (주변 기기 스캔 중)");
        }
        catch (Exception ex)
        {
            SetStatus($"기기 검색 오류: {ex.Message}");
        }
        finally
        {
            RefreshDevicesBtn.IsEnabled = true;
        }
    }

    private async void Connect_Click(object sender, RoutedEventArgs e)
    {
        if (PeerCombo.SelectedItem is not PeerDisplayItem selected)
        {
            MessageBox.Show(this, "연결할 대상 기기를 선택해 주세요.", "안내", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }

        if (_transferCts is not null)
        {
            var confirm = MessageBox.Show(this, "진행 중인 전송을 취소하고 기기를 교체할까요?", "기기 교체", MessageBoxButton.YesNo, MessageBoxImage.Question);
            if (confirm != MessageBoxResult.Yes) return;
            _transferCts.Cancel();
        }

        ConnectBtn.IsEnabled = false;
        SetStatus($"'{selected.Peer.Name}'에 연결 중...");
        try
        {
            _bt.StopDiscovery();
            var session = await _bt.ConnectAsync(selected.Peer, _localSandbox, _config.DeviceName);
            AttachSession(session);
            await OnConnectedAsync(session, _bt.ConnectedPeer ?? selected.Peer);
        }
        catch (Exception ex)
        {
            SetStatus($"연결 실패: {ex.Message}");
            MessageBox.Show(this, ex.Message, "블루투스 연결 실패", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
        finally
        {
            ConnectBtn.IsEnabled = true;
        }
    }

    private async void Disconnect_Click(object sender, RoutedEventArgs e)
    {
        await StopWifiAsync();
        await _bt.DisconnectSessionAsync();
        OnDisconnected("사용자가 연결을 끊었습니다.");
    }

    private BtFsSession? TransferSession => _wifi.Session ?? _bt.ActiveSession;

    private async Task StopWifiAsync()
    {
        await _wifi.StopAsync();
        WifiBtn.Content = "Wi-Fi 고속";
    }

    private async void Wifi_Click(object sender, RoutedEventArgs e)
    {
        if (_transferCts is not null)
        {
            MessageBox.Show(this, "전송이 끝난 뒤에 눌러 주세요.", "안내", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }
        if (_wifi.Session is not null)
        {
            await StopWifiAsync();
            SetStatus("Wi-Fi 고속 연결을 껐습니다. 블루투스로 전송합니다.");
            return;
        }
        if (_bt.ActiveSession is not { } control) return;
        if (control.RemoteInfo is not { WifiDirect: true })
        {
            MessageBox.Show(this, "휴대폰의 BtFileSync를 1.0.8 이상으로 업데이트해 주세요. (Android 10 이상 필요)", "Wi-Fi 고속", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }

        WifiBtn.IsEnabled = false;
        SetStatus("Wi-Fi 직접 연결 중... 휴대폰에 뜨는 연결 창에서 허용을 눌러 주세요.");
        try
        {
            var session = await _wifi.ConnectAsync(control, _localSandbox, _config.DeviceName);
            AttachSession(session);
            WifiBtn.Content = "Wi-Fi 끄기";
            SetStatus("Wi-Fi 고속 연결 완료. 이제 파일을 Wi-Fi로 보냅니다.");
        }
        catch (Exception ex)
        {
            SetStatus($"Wi-Fi 연결 실패: {ex.Message} (블루투스로 계속 사용할 수 있습니다)");
        }
        finally
        {
            WifiBtn.IsEnabled = _bt.ActiveSession is not null;
        }
    }

    private void AttachSession(BtFsSession session)
    {
        session.ProgressChanged += prog => Dispatcher.Invoke(() =>
        {
            var pct = prog.TotalBytes > 0 ? Math.Min(100.0, prog.BytesTransferred * 100.0 / prog.TotalBytes) : 100.0;
            TransferProgressBar.Value = pct;
            var speedStr = prog.BytesPerSecond >= 1024 * 1024
                ? $"{prog.BytesPerSecond / (1024 * 1024):F2} MB/s"
                : $"{prog.BytesPerSecond / 1024:F0} KB/s";
            var arrow = prog.IsUpload ? "↓ 송신" : "↑ 수신";
            SetStatus($"{arrow}: {prog.FileName} ({pct:F0}%, {speedStr})");
        });

        session.RemoteDirectoryChanged += () => Dispatcher.Invoke(() =>
        {
            if (!string.IsNullOrEmpty(_currentLocalPath))
                LoadLocalDirectory(_currentLocalPath);
        });
    }

    private async Task OnConnectedAsync(BtFsSession session, BluetoothPeerInfo peer)
    {
        PowerKeepAwake.PreventSleep(keepDisplayOn: false);
        DisconnectBtn.IsEnabled = true;
        await StopWifiAsync();
        WifiBtn.IsEnabled = true;
        RemoteDisconnectedOverlay.Visibility = Visibility.Collapsed;
        RemoteTitleText.Text = $"▼ 타 기기 ({peer.Name})";

        var info = session.RemoteInfo ?? await session.HandshakeAsync();
        _remoteRoots = info.Roots;
        RemoteRootCombo.ItemsSource = _remoteRoots;
        if (_remoteRoots.Count > 0)
        {
            RemoteRootCombo.SelectedIndex = 0;
            await LoadRemoteDirectoryAsync(_remoteRoots[0].Path);
        }
        SetStatus($"'{info.DeviceName}' ({info.Os}) 연결 완료");
    }

    private void OnDisconnected(string reason)
    {
        PowerKeepAwake.AllowSleep();
        DisconnectBtn.IsEnabled = false;
        WifiBtn.IsEnabled = false;
        _ = StopWifiAsync();
        RemoteDisconnectedOverlay.Visibility = Visibility.Visible;
        RemoteTitleText.Text = "▼ 타 기기 (연결 안 됨)";
        RemotePathText.Text = string.Empty;
        _remoteItems.Clear();
        _remoteRoots = new();
        RemoteRootCombo.ItemsSource = null;
        SetStatus(reason);
    }

    // === Local Explorer ===
    private void LoadLocalDirectory(string path)
    {
        try
        {
            var safe = _localSandbox.ResolveAllowedPath(path);
            var dir = new DirectoryInfo(safe);
            _currentLocalPath = dir.FullName;
            LocalPathText.Text = _currentLocalPath;

            _localItems.Clear();
            foreach (var entry in dir.EnumerateFileSystemInfos()
                         .OrderByDescending(e => (e.Attributes & FileAttributes.Directory) != 0)
                         .ThenBy(e => e.Name, StringComparer.OrdinalIgnoreCase))
            {
                var isDir = (entry.Attributes & FileAttributes.Directory) != 0;
                var size = isDir ? 0L : ((FileInfo)entry).Length;
                _localItems.Add(new FileRowItem(entry.Name, entry.FullName, isDir, size, entry.LastWriteTimeUtc.ToString("O")));
            }
        }
        catch (Exception ex)
        {
            SetStatus($"로컬 폴더 조회 오류: {ex.Message}");
        }
    }

    private void LocalRoot_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (LocalRootCombo.SelectedItem is RootEntry root)
            LoadLocalDirectory(root.Path);
    }

    private void LocalCollapse_Click(object sender, RoutedEventArgs e)
    {
        _localCollapsed = !_localCollapsed;
        LocalBodyGrid.Visibility = _localCollapsed ? Visibility.Collapsed : Visibility.Visible;
        LocalPaneRow.Height = _localCollapsed ? GridLength.Auto : new GridLength(1, GridUnitType.Star);
        LocalCollapseBtn.Content = _localCollapsed ? "▸ 펼치기" : "▾ 접기";
    }

    private void RemoteCollapse_Click(object sender, RoutedEventArgs e)
    {
        _remoteCollapsed = !_remoteCollapsed;
        RemoteBodyGrid.Visibility = _remoteCollapsed ? Visibility.Collapsed : Visibility.Visible;
        RemotePaneRow.Height = _remoteCollapsed ? GridLength.Auto : new GridLength(1, GridUnitType.Star);
        RemoteCollapseBtn.Content = _remoteCollapsed ? "▸ 펼치기" : "▾ 접기";
    }

    private void LocalOpen_Click(object sender, RoutedEventArgs e)
    {
        if (LocalListView.SelectedItem is FileRowItem row)
        {
            if (row.IsDir) LoadLocalDirectory(row.FullPath);
            else OpenLocalFileWithDefaultApp(row.FullPath);
        }
    }

    private void LocalList_DoubleClick(object sender, MouseButtonEventArgs e)
    {
        if (FindAncestor<ListViewItem>(e.OriginalSource as DependencyObject) is null) return;
        if (LocalListView.SelectedItem is FileRowItem row)
        {
            if (row.IsDir) LoadLocalDirectory(row.FullPath);
            else OpenLocalFileWithDefaultApp(row.FullPath);
        }
    }

    private void OpenLocalFileWithDefaultApp(string filePath)
    {
        try
        {
            Process.Start(new ProcessStartInfo(filePath) { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            MessageBox.Show(this, $"파일을 열 수 없습니다: {ex.Message}", "파일 열기 오류", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private void LocalUp_Click(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrEmpty(_currentLocalPath)) return;
        if (_localSandbox.Roots.Any(r => string.Equals(r.Path, _currentLocalPath, StringComparison.OrdinalIgnoreCase)))
            return;
        var parent = Directory.GetParent(_currentLocalPath)?.FullName;
        if (parent is not null)
            LoadLocalDirectory(parent);
    }

    private void LocalRefresh_Click(object sender, RoutedEventArgs e)
    {
        if (!string.IsNullOrEmpty(_currentLocalPath))
            LoadLocalDirectory(_currentLocalPath);
    }

    private void LocalMkdir_Click(object sender, RoutedEventArgs e)
    {
        var dlg = new PromptDialog("새 폴더", "생성할 폴더 이름:", "새 폴더") { Owner = this };
        if (dlg.ShowDialog() != true) return;
        try
        {
            var clean = SandboxPathResolver.ValidateSingleName(dlg.ResponseText);
            var dest = _localSandbox.ResolveAllowedPath(Path.Combine(_currentLocalPath, clean));
            Directory.CreateDirectory(dest);
            LoadLocalDirectory(_currentLocalPath);
        }
        catch (Exception ex)
        {
            MessageBox.Show(this, ex.Message, "폴더 생성 실패", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private void LocalList_KeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.F2) LocalRename_Click(sender, e);
        else if (e.Key == Key.Delete) LocalDelete_Click(sender, e);
    }

    private void LocalRename_Click(object sender, RoutedEventArgs e)
    {
        if (LocalListView.SelectedItem is not FileRowItem row)
        {
            MessageBox.Show(this, "이름을 변경할 파일 또는 폴더를 먼저 선택해 주세요.", "안내", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }
        var dlg = new PromptDialog("이름 변경", "새 이름 (확장자 포함):", row.Name) { Owner = this };
        if (dlg.ShowDialog() != true) return;
        try
        {
            var clean = SandboxPathResolver.ValidateSingleName(dlg.ResponseText);
            var dest = _localSandbox.ResolveAllowedPath(Path.Combine(_currentLocalPath, clean));
            if (string.Equals(row.FullPath, dest, StringComparison.OrdinalIgnoreCase))
            {
                if (string.Equals(row.FullPath, dest, StringComparison.Ordinal)) return;
                var temp = Path.Combine(_currentLocalPath, $".bt_tmp_{Guid.NewGuid():N}");
                if (row.IsDir) { Directory.Move(row.FullPath, temp); Directory.Move(temp, dest); }
                else { File.Move(row.FullPath, temp); File.Move(temp, dest); }
            }
            else if (row.IsDir) Directory.Move(row.FullPath, dest);
            else File.Move(row.FullPath, dest);
            LoadLocalDirectory(_currentLocalPath);
        }
        catch (Exception ex)
        {
            MessageBox.Show(this, ex.Message, "이름 변경 실패", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private void LocalDelete_Click(object sender, RoutedEventArgs e)
    {
        var selected = LocalListView.SelectedItems.Cast<FileRowItem>().ToList();
        if (selected.Count == 0) return;
        if (MessageBox.Show(this, $"내 기기에서 선택한 {selected.Count}개 항목을 삭제할까요?", "삭제 확인",
                MessageBoxButton.YesNo, MessageBoxImage.Warning) != MessageBoxResult.Yes) return;

        foreach (var item in selected)
        {
            try
            {
                var safe = _localSandbox.ResolveAllowedPath(item.FullPath);
                if (item.IsDir) Directory.Delete(safe, true);
                else File.Delete(safe);
            }
            catch (Exception ex)
            {
                MessageBox.Show(this, $"{item.Name}: {ex.Message}", "삭제 오류", MessageBoxButton.OK, MessageBoxImage.Warning);
            }
        }
        LoadLocalDirectory(_currentLocalPath);
    }

    // === Remote Explorer ===
    private async Task LoadRemoteDirectoryAsync(string path)
    {
        if (_bt.ActiveSession is null) return;
        try
        {
            var res = await _bt.ActiveSession.ListRemoteAsync(path);
            if (!res.Ok)
            {
                SetStatus($"원격 조회 실패: {res.Error}");
                return;
            }
            _currentRemotePath = res.Path;
            RemotePathText.Text = _currentRemotePath;
            _remoteItems.Clear();
            foreach (var e in res.Entries)
                _remoteItems.Add(new FileRowItem(e.Name, e.Path, e.IsDir, e.Size, e.ModifiedUtc));
        }
        catch (Exception ex)
        {
            SetStatus($"원격 조회 오류: {ex.Message}");
        }
    }

    private async void RemoteRoot_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (RemoteRootCombo.SelectedItem is RootEntry root)
            await LoadRemoteDirectoryAsync(root.Path);
    }

    private async void RemoteOpen_Click(object sender, RoutedEventArgs e)
    {
        if (RemoteListView.SelectedItem is FileRowItem row)
        {
            if (row.IsDir) await LoadRemoteDirectoryAsync(row.FullPath);
            else await OpenRemoteFilePreviewAsync(row);
        }
    }

    private async void RemoteList_DoubleClick(object sender, MouseButtonEventArgs e)
    {
        if (FindAncestor<ListViewItem>(e.OriginalSource as DependencyObject) is null) return;
        if (RemoteListView.SelectedItem is FileRowItem row)
        {
            if (row.IsDir) await LoadRemoteDirectoryAsync(row.FullPath);
            else await OpenRemoteFilePreviewAsync(row);
        }
    }

    private async Task OpenRemoteFilePreviewAsync(FileRowItem row)
    {
        if (_bt.ActiveSession is null) return;
        var previewDir = Path.Combine(Path.GetTempPath(), "BtFileSync_Preview");
        Directory.CreateDirectory(previewDir);
        var tempDest = Path.Combine(previewDir, row.Name);

        await RunTransferBatchAsync(async ct =>
        {
            SetStatus($"미리보기 다운로드 중: {row.Name}");
            var downloaded = await TransferSession!.DownloadFileAsync(
                row.FullPath,
                tempDest,
                overwrite: "overwrite",
                deleteRemoteOnSuccess: false,
                ct: ct,
                allowArbitraryLocalDest: true);
            OpenLocalFileWithDefaultApp(downloaded);
        });
    }

    private async void RemoteUp_Click(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrEmpty(_currentRemotePath)) return;
        if (_remoteRoots.Any(r => string.Equals(r.Path.TrimEnd('/', '\\'), _currentRemotePath.TrimEnd('/', '\\'), StringComparison.OrdinalIgnoreCase)))
            return;
        var sep = _currentRemotePath.Contains('\\') ? '\\' : '/';
        var trimmed = _currentRemotePath.TrimEnd('/', '\\');
        var idx = trimmed.LastIndexOf(sep);
        if (idx > 0)
            await LoadRemoteDirectoryAsync(trimmed[..idx]);
    }

    private async void RemoteRefresh_Click(object sender, RoutedEventArgs e)
    {
        if (!string.IsNullOrEmpty(_currentRemotePath))
            await LoadRemoteDirectoryAsync(_currentRemotePath);
    }

    private async void RemoteMkdir_Click(object sender, RoutedEventArgs e)
    {
        if (_bt.ActiveSession is null || string.IsNullOrEmpty(_currentRemotePath)) return;
        var dlg = new PromptDialog("타 기기 새 폴더", "생성할 폴더 이름:", "새 폴더") { Owner = this };
        if (dlg.ShowDialog() != true) return;
        var sep = _currentRemotePath.Contains('\\') ? "\\" : "/";
        var target = _currentRemotePath.TrimEnd('/', '\\') + sep + dlg.ResponseText.Trim();
        var res = await _bt.ActiveSession.MakeRemoteDirectoryAsync(target);
        if (!res.Ok) MessageBox.Show(this, res.Error, "원격 폴더 생성 실패", MessageBoxButton.OK, MessageBoxImage.Warning);
        await LoadRemoteDirectoryAsync(_currentRemotePath);
    }

    private void RemoteList_KeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.F2) RemoteRename_Click(sender, e);
        else if (e.Key == Key.Delete) RemoteDelete_Click(sender, e);
    }

    private async void RemoteRename_Click(object sender, RoutedEventArgs e)
    {
        if (_bt.ActiveSession is null) return;
        if (RemoteListView.SelectedItem is not FileRowItem row)
        {
            MessageBox.Show(this, "이름을 변경할 파일 또는 폴더를 먼저 선택해 주세요.", "안내", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }
        var dlg = new PromptDialog("타 기기 이름 변경", "새 이름 (확장자 포함):", row.Name) { Owner = this };
        if (dlg.ShowDialog() != true) return;
        var res = await _bt.ActiveSession.RenameRemoteAsync(row.FullPath, dlg.ResponseText.Trim());
        if (!res.Ok) MessageBox.Show(this, res.Error, "원격 이름 변경 실패", MessageBoxButton.OK, MessageBoxImage.Warning);
        await LoadRemoteDirectoryAsync(_currentRemotePath);
    }

    private async void RemoteDelete_Click(object sender, RoutedEventArgs e)
    {
        if (_bt.ActiveSession is null) return;
        var selected = RemoteListView.SelectedItems.Cast<FileRowItem>().ToList();
        if (selected.Count == 0) return;
        if (MessageBox.Show(this, $"타 기기에서 선택한 {selected.Count}개 항목을 삭제할까요?", "원격 삭제 확인",
                MessageBoxButton.YesNo, MessageBoxImage.Warning) != MessageBoxResult.Yes) return;

        foreach (var item in selected)
        {
            var res = await _bt.ActiveSession.DeleteRemoteAsync(item.FullPath);
            if (!res.Ok)
                MessageBox.Show(this, $"{item.Name}: {res.Error}", "원격 삭제 오류", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
        await LoadRemoteDirectoryAsync(_currentRemotePath);
    }

    // === Drag & Drop ===
    private static T? FindAncestor<T>(DependencyObject? current) where T : DependencyObject
    {
        while (current is not null)
        {
            if (current is T match) return match;
            current = VisualTreeHelper.GetParent(current);
        }
        return null;
    }

    private void LocalList_PreviewMouseLeftButtonDown(object sender, MouseButtonEventArgs e)
    {
        _localPointerDown = FindAncestor<ListViewItem>(e.OriginalSource as DependencyObject) is not null;
        _localDragStart = e.GetPosition(LocalListView);
    }

    private void LocalList_MouseMove(object sender, MouseEventArgs e)
    {
        if (!_localPointerDown || e.LeftButton != MouseButtonState.Pressed)
        {
            _localPointerDown = false;
            return;
        }
        var diff = e.GetPosition(LocalListView) - _localDragStart;
        if (Math.Abs(diff.X) < SystemParameters.MinimumHorizontalDragDistance &&
            Math.Abs(diff.Y) < SystemParameters.MinimumVerticalDragDistance)
            return;

        var selected = LocalListView.SelectedItems.Cast<FileRowItem>().ToList();
        if (selected.Count == 0) return;
        _localPointerDown = false;

        var data = new DataObject();
        data.SetData("BtFileSync.LocalRows", selected);
        data.SetData(DataFormats.FileDrop, selected.Select(s => s.FullPath).ToArray());
        DragDrop.DoDragDrop(LocalListView, data, DragDropEffects.Copy | DragDropEffects.Move);
    }

    private void LocalList_DragOver(object sender, DragEventArgs e)
    {
        if (e.Data.GetDataPresent("BtFileSync.RemoteRows"))
        {
            e.Effects = (e.KeyStates & DragDropKeyStates.ShiftKey) != 0 ? DragDropEffects.Move : DragDropEffects.Copy;
        }
        else
        {
            e.Effects = DragDropEffects.None;
        }
        e.Handled = true;
    }

    private async void LocalList_Drop(object sender, DragEventArgs e)
    {
        if (_bt.ActiveSession is null || string.IsNullOrEmpty(_currentLocalPath)) return;
        if (e.Data.GetData("BtFileSync.RemoteRows") is not List<FileRowItem> items || items.Count == 0) return;

        bool move = (e.KeyStates & DragDropKeyStates.ShiftKey) != 0;
        await RunTransferBatchAsync(async ct =>
        {
            foreach (var item in items)
            {
                await DownloadItemRecursiveAsync(TransferSession!, item, _currentLocalPath, move, ct);
            }
            LoadLocalDirectory(_currentLocalPath);
            if (move) await LoadRemoteDirectoryAsync(_currentRemotePath);
        });
    }

    private void RemoteList_PreviewMouseLeftButtonDown(object sender, MouseButtonEventArgs e)
    {
        _remotePointerDown = FindAncestor<ListViewItem>(e.OriginalSource as DependencyObject) is not null;
        _remoteDragStart = e.GetPosition(RemoteListView);
    }

    private void RemoteList_MouseMove(object sender, MouseEventArgs e)
    {
        if (!_remotePointerDown || e.LeftButton != MouseButtonState.Pressed)
        {
            _remotePointerDown = false;
            return;
        }
        var diff = e.GetPosition(RemoteListView) - _remoteDragStart;
        if (Math.Abs(diff.X) < SystemParameters.MinimumHorizontalDragDistance &&
            Math.Abs(diff.Y) < SystemParameters.MinimumVerticalDragDistance)
            return;

        var selected = RemoteListView.SelectedItems.Cast<FileRowItem>().ToList();
        if (selected.Count == 0) return;
        _remotePointerDown = false;

        var data = new DataObject();
        data.SetData("BtFileSync.RemoteRows", selected);
        DragDrop.DoDragDrop(RemoteListView, data, DragDropEffects.Copy | DragDropEffects.Move);
    }

    private void RemoteList_DragOver(object sender, DragEventArgs e)
    {
        if (_bt.ActiveSession is not null &&
            (e.Data.GetDataPresent("BtFileSync.LocalRows") || e.Data.GetDataPresent(DataFormats.FileDrop)))
        {
            e.Effects = (e.KeyStates & DragDropKeyStates.ShiftKey) != 0 ? DragDropEffects.Move : DragDropEffects.Copy;
        }
        else
        {
            e.Effects = DragDropEffects.None;
        }
        e.Handled = true;
    }

    private async void RemoteList_Drop(object sender, DragEventArgs e)
    {
        if (_bt.ActiveSession is null || string.IsNullOrEmpty(_currentRemotePath)) return;
        bool move = (e.KeyStates & DragDropKeyStates.ShiftKey) != 0;

        if (e.Data.GetData("BtFileSync.LocalRows") is List<FileRowItem> items && items.Count > 0)
        {
            await RunTransferBatchAsync(async ct =>
            {
                foreach (var item in items)
                {
                    await UploadItemRecursiveAsync(TransferSession!, item.FullPath, _currentRemotePath, item.IsDir, move, ct);
                }
                LoadLocalDirectory(_currentLocalPath);
                await LoadRemoteDirectoryAsync(_currentRemotePath);
            });
            return;
        }

        if (e.Data.GetData(DataFormats.FileDrop) is string[] droppedPaths && droppedPaths.Length > 0)
        {
            await RunTransferBatchAsync(async ct =>
            {
                foreach (var path in droppedPaths)
                {
                    bool isDir = Directory.Exists(path);
                    await UploadItemRecursiveAsync(TransferSession!, path, _currentRemotePath, isDir, move: false, ct, allowArbitrarySource: true);
                }
                await LoadRemoteDirectoryAsync(_currentRemotePath);
            });
        }
    }

    // === Transfer Operations ===
    private async void CopyToRemote_Click(object sender, RoutedEventArgs e) => await TransferLocalToRemoteAsync(move: false);
    private async void MoveToRemote_Click(object sender, RoutedEventArgs e) => await TransferLocalToRemoteAsync(move: true);
    private async void CopyToLocal_Click(object sender, RoutedEventArgs e) => await TransferRemoteToLocalAsync(move: false);
    private async void MoveToLocal_Click(object sender, RoutedEventArgs e) => await TransferRemoteToLocalAsync(move: true);

    private async Task TransferLocalToRemoteAsync(bool move)
    {
        if (_bt.ActiveSession is null || string.IsNullOrEmpty(_currentRemotePath))
        {
            MessageBox.Show(this, "먼저 대상 블루투스 기기에 연결해 주세요.", "안내", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }
        var selected = LocalListView.SelectedItems.Cast<FileRowItem>().ToList();
        if (selected.Count == 0) return;

        await RunTransferBatchAsync(async ct =>
        {
            foreach (var item in selected)
            {
                await UploadItemRecursiveAsync(TransferSession!, item.FullPath, _currentRemotePath, item.IsDir, move, ct);
            }
            LoadLocalDirectory(_currentLocalPath);
            await LoadRemoteDirectoryAsync(_currentRemotePath);
        });
    }

    private async Task UploadItemRecursiveAsync(BtFsSession session, string localPath, string remoteDir, bool isDir, bool move, CancellationToken ct, bool allowArbitrarySource = false)
    {
        var sep = remoteDir.Contains('\\') ? "\\" : "/";
        var name = Path.GetFileName(localPath.TrimEnd(Path.DirectorySeparatorChar));
        var remoteTarget = remoteDir.TrimEnd('/', '\\') + sep + name;

        if (!isDir)
        {
            var verify = await session.UploadFileAsync(localPath, remoteTarget, _config.ConflictPolicy, move, ct, allowArbitrarySource);
            if (!verify.Ok) throw new IOException(verify.Error ?? "Upload verification failed.");
            return;
        }

        await session.MakeRemoteDirectoryAsync(remoteTarget, ct);
        foreach (var child in new DirectoryInfo(localPath).EnumerateFileSystemInfos())
        {
            var childIsDir = (child.Attributes & FileAttributes.Directory) != 0;
            await UploadItemRecursiveAsync(session, child.FullName, remoteTarget, childIsDir, move, ct, allowArbitrarySource);
        }
        if (move && !Directory.EnumerateFileSystemEntries(localPath).Any())
        {
            Directory.Delete(localPath, false);
        }
    }

    private async Task TransferRemoteToLocalAsync(bool move)
    {
        if (_bt.ActiveSession is null || string.IsNullOrEmpty(_currentLocalPath))
        {
            MessageBox.Show(this, "먼저 대상 블루투스 기기에 연결해 주세요.", "안내", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }
        var selected = RemoteListView.SelectedItems.Cast<FileRowItem>().ToList();
        if (selected.Count == 0) return;

        await RunTransferBatchAsync(async ct =>
        {
            foreach (var item in selected)
            {
                await DownloadItemRecursiveAsync(TransferSession!, item, _currentLocalPath, move, ct);
            }
            LoadLocalDirectory(_currentLocalPath);
            await LoadRemoteDirectoryAsync(_currentRemotePath);
        });
    }

    private async Task DownloadItemRecursiveAsync(BtFsSession session, FileRowItem remoteItem, string localDir, bool move, CancellationToken ct)
    {
        var localTarget = Path.Combine(localDir, remoteItem.Name);
        if (!remoteItem.IsDir)
        {
            await session.DownloadFileAsync(remoteItem.FullPath, localTarget, _config.ConflictPolicy, move, ct);
            return;
        }

        Directory.CreateDirectory(localTarget);
        var list = await session.ListRemoteAsync(remoteItem.FullPath, ct);
        if (!list.Ok) throw new IOException(list.Error ?? "Failed to list remote folder.");

        foreach (var child in list.Entries)
        {
            await DownloadItemRecursiveAsync(session, new FileRowItem(child.Name, child.Path, child.IsDir, child.Size, child.ModifiedUtc), localTarget, move, ct);
        }
        if (move)
        {
            await session.DeleteRemoteAsync(remoteItem.FullPath, ct);
        }
    }

    private async Task RunTransferBatchAsync(Func<CancellationToken, Task> action)
    {
        if (_transferCts is not null)
        {
            MessageBox.Show(this, "이미 다른 전송이 진행 중입니다.", "안내", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }

        _transferCts = new CancellationTokenSource();
        CancelTransferBtn.IsEnabled = true;
        TransferProgressBar.Value = 0;
        PowerKeepAwake.PreventSleep(keepDisplayOn: true);
        try
        {
            await action(_transferCts.Token);
            TransferProgressBar.Value = 100;
            SetStatus("전송 완료!");
        }
        catch (OperationCanceledException)
        {
            SetStatus("전송이 취소되었습니다.");
        }
        catch (Exception ex)
        {
            SetStatus($"전송 오류: {ex.Message}");
            MessageBox.Show(this, ex.Message, "전송 실패", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
        finally
        {
            if (_bt.ActiveSession is not null) PowerKeepAwake.PreventSleep(keepDisplayOn: false);
            else PowerKeepAwake.AllowSleep();
            CancelTransferBtn.IsEnabled = false;
            _transferCts.Dispose();
            _transferCts = null;
        }
    }

    private void CancelTransfer_Click(object sender, RoutedEventArgs e) => _transferCts?.Cancel();

    private void ConflictPolicy_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (!IsLoaded) return;
        if (ConflictPolicyCombo.SelectedItem is ComboBoxItem { Tag: string policy })
        {
            _config.ConflictPolicy = policy;
            _config.Save();
        }
    }

    private void ManageSharedFolders_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFolderDialog
        {
            Title = "공유 폴더 추가 (선택한 폴더가 타 기기에 공유됩니다)",
            Multiselect = false
        };
        if (dialog.ShowDialog(this) != true) return;

        var full = Path.GetFullPath(dialog.FolderName);
        if (!_config.SharedFolders.Contains(full, StringComparer.OrdinalIgnoreCase))
        {
            _config.SharedFolders.Add(full);
            _config.Save();
            _localSandbox.UpdateRoots(_config.ToRootEntries());
            BindLocalRoots();
            SetStatus($"공유 폴더 추가됨: {full} (상대 기기에서 새로고침 시 반영)");
        }
    }

    private async void CheckUpdate_Click(object sender, RoutedEventArgs e)
    {
        var urlDlg = new PromptDialog("GitHub 업데이트 확인", "GitHub Releases latest.json 주소:", _config.LatestManifestUrl) { Owner = this };
        if (urlDlg.ShowDialog() != true) return;
        _config.LatestManifestUrl = urlDlg.ResponseText.Trim();
        _config.Save();

        UpdateBtn.IsEnabled = false;
        SetStatus("GitHub 업데이트 확인 중...");
        try
        {
            var check = await _updater.CheckWindowsUpdateAsync(_config.LatestManifestUrl);
            if (!check.HasUpdate || check.Asset is null)
            {
                SetStatus($"현재 최신 버전입니다 (v{check.CurrentVersion}).");
                MessageBox.Show(this, $"현재 최신 버전(v{check.CurrentVersion})을 사용 중입니다.", "업데이트 확인", MessageBoxButton.OK, MessageBoxImage.Information);
                return;
            }

            var answer = MessageBox.Show(
                this,
                $"새 버전 v{check.LatestVersion}이 있습니다.\n\n{check.ReleaseNotes}\n\n지금 다운로드하여 교체 재시작할까요?",
                "업데이트 가능",
                MessageBoxButton.YesNo,
                MessageBoxImage.Question);
            if (answer != MessageBoxResult.Yes) return;

            var progress = new Progress<double>(p => Dispatcher.Invoke(() =>
            {
                TransferProgressBar.Value = p * 100.0;
                SetStatus($"업데이트 다운로드 중... {p * 100:F0}%");
            }));

            await _updater.DownloadAndApplyWindowsSelfUpdateAsync(check.Asset, progress);
            Application.Current.Shutdown();
        }
        catch (Exception ex)
        {
            SetStatus($"업데이트 확인 실패: {ex.Message}");
            MessageBox.Show(this, ex.Message, "업데이트 오류", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
        finally
        {
            UpdateBtn.IsEnabled = true;
        }
    }

    private void SetStatus(string text) => StatusText.Text = text;
}

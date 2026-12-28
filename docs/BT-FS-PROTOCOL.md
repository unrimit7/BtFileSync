# BT-FS v1 (Bluetooth File Sync) Protocol Specification

`BT-FS v1`은 Windows PC와 Android 기기 간 **Bluetooth Classic (RFCOMM / SPP)** 스트림 위에서 양방향 파일 탐색기(목록 조회, 복사, 이동, 삭제, 폴더 생성) 및 고속 바이너리 파일 전송을 수행하기 위한 공용 프로토콜입니다.

---

## 1. 서비스 식별 (Service Discovery)

- **Service Name**: `BtFileSync`
- **RFCOMM Service UUID**: `7E570001-B7F5-4A11-9D3E-1A2B3C4D5E6F`
- **Role**: 양쪽 기기 모두 실행 시 RFCOMM Server(Listener)를 열어 두며, 어느 쪽에서든 Client로 연결할 수 있습니다. 연결 수립 후에는 연결 방향과 무관하게 **대등한 양방향 RPC 세션**으로 동작합니다.

---

## 2. 바이너리 프레임 구조 (Length-Prefixed Framing)

RFCOMM은 메시지 경계가 없는 바이트 스트림이므로, 모든 메시지는 아래 고정 15바이트 헤더 + 가변 데이터로 프레이밍합니다.
*(모든 다중 바이트 정수는 **Big-Endian (Network Byte Order)** 입니다.)*

```text
Offset  Size    Field        Description
0       2       Magic        고정 ASCII "BF" (0x42, 0x46)
2       1       Version      프로토콜 버전 (0x01)
3       1       Type         메시지 타입 코드 (아래 표 참조)
4       1       Flags        비트 플래그 (0x01: ERROR, 0x02: EOF)
5       4       ReqId        uint32 요청/응답 상관 ID
9       2       HeaderLen    uint16 UTF-8 JSON 메타데이터 길이 (0..65535)
11      4       PayloadLen   uint32 Raw Binary 페이로드 길이
15      H       HeaderJson   UTF-8 JSON 문자열 (HeaderLen 바이트)
15+H    P       Payload      Raw Binary 바이트 (PayloadLen 바이트)
```

### 안전 제한
- 단일 프레임 최대 `HeaderLen`: `64 KB`
- 단일 프레임 최대 `PayloadLen`: `1 MB` (권장 청크 크기: `64 KB = 65536 bytes`)
- `Magic != "BF"` 또는 허용 크기 초과 시 즉시 연결 종료 및 오류 보고.

---

## 3. 메시지 타입 (`Type`)

| Code | Name | 방향 | Header JSON 주요 필드 | Payload |
|---|---|---|---|---|
| `0x01` | `HELLO` | 양방향 | `deviceName`, `os` (`"windows"`\|`"android"`), `appVersion`, `protocolVersion`, `maxChunkSize` | 없음 |
| `0x02` | `HELLO_ACK` | 응답 | `deviceName`, `os`, `appVersion`, `protocolVersion`, `roots`: `[{id, name, path}]` | 없음 |
| `0x10` | `LIST_REQ` | 요청 | `path` (상대/허용 루트 기준 경로) | 없음 |
| `0x11` | `LIST_RES` | 응답 | `path`, `entries`: `[{name, path, isDir, size, modifiedUtc}]` | 없음 |
| `0x12` | `MKDIR_REQ` | 요청 | `path` | 없음 |
| `0x13` | `DELETE_REQ` | 요청 | `path` | 없음 |
| `0x14` | `RENAME_REQ` | 요청 | `path`, `newName` | 없음 |
| `0x1F` | `OP_RES` | 응답 | `ok` (`bool`), `error` (`string?`) | 없음 |
| `0x20` | `PUT_INIT` | 송신→수신 | `transferId`, `destPath`, `fileSize`, `sha256`, `overwrite` (`"overwrite"`\|`"rename"`\|`"skip"`) | 없음 |
| `0x21` | `PUT_ACK` | 수신→송신 | `transferId`, `accepted` (`bool`), `finalPath`, `error?` | 없음 |
| `0x22` | `DATA_CHUNK` | 송신→수신 | `transferId`, `offset` (`uint64`) | Raw File Bytes |
| `0x23` | `PUT_FINISH` | 송신→수신 | `transferId`, `sha256` | 없음 |
| `0x24` | `VERIFY_RES` | 수신→송신 | `transferId`, `ok` (`bool`), `actualSha256`, `finalPath`, `error?` | 없음 |
| `0x30` | `GET_REQ` | 수신→송신 | `transferId`, `remotePath` | 없음 |
| `0x31` | `GET_META` | 송신→수신 | `transferId`, `fileName`, `fileSize`, `sha256`, `ok`, `error?` | 없음 |
| `0x40` | `CANCEL` | 양방향 | `transferId`, `reason?` | 없음 |
| `0x50` | `PING` | 양방향 | `ts` | 없음 |
| `0x51` | `PONG` | 양방향 | `ts` | 없음 |
| `0x60` | `WIFI_OFFER` | PC→Android | `ssid`, `passphrase`, `token` (`HELLO_ACK`의 `wifiDirect`가 `true`일 때만 전송) | 없음 |
| `0x61` | `WIFI_READY` | 응답 | `ok`, `host`, `port`, `error?` | 없음 |

---

## 4. 안전한 파일 전송 & 이동(Move) 시퀀스

1. **임시 파일 쓰기**: 수신 측은 `destPath`에 바로 쓰지 않고 `<destPath>.btpart`에 기록합니다.
2. **해시 검증**: 송신 측이 모든 `DATA_CHUNK` 전송 후 `PUT_FINISH(sha256)`를 보내면, 수신 측은 `.btpart`의 SHA-256을 계산해 일치할 때만 `destPath`로 원자적 이동(rename)하고 `VERIFY_RES(ok=true)`를 반환합니다.
3. **이동(Move) 처리**: 복사 대상의 `VERIFY_RES(ok=true)`가 확인된 뒤에만 원본 파일에 대해 `DELETE_REQ`(또는 로컬 삭제)를 실행합니다. 전송 중 끊김 시 `.btpart`만 정리되며 원본 유실이 발생하지 않습니다.
4. **경로 보안 (Path Traversal 방지)**: 수신 측은 모든 요청 경로를 `Path.GetFullPath` / `File.canonicalPath`로 정규화한 뒤, 사용자가 허용한 `allowedRoots` 하위인지 검증합니다.

---

## 5. GitHub Releases `latest.json` 스키마

```json
{
  "protocolVersion": 1,
  "releasedAt": "2026-12-03T00:00:00Z",
  "releaseNotes": "초기 릴리즈",
  "windows": {
    "version": "1.0.0",
    "url": "https://github.com/<owner>/<repo>/releases/download/v1.0.0/BtFileSync-win-x64.exe",
    "sha256": "<hex>"
  },
  "android": {
    "version": "1.0.0",
    "url": "https://github.com/<owner>/<repo>/releases/download/v1.0.0/BtFileSync-android.apk",
    "sha256": "<hex>"
  }
}
```

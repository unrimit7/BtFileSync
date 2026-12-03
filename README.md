# BtFileSync (Angel Series)

Windows PC와 Android 기기 간 **Bluetooth Classic (RFCOMM / SPP)** 고속 양방향 파일 이동 및 듀얼 탐색기 프로그램입니다.

## 주요 구성
- `docs/BT-FS-PROTOCOL.md` — `BT-FS v1` 양방향 바이너리 프레이밍/파일 RPC 규격
- `windows/` — C# .NET 8 WPF 기반 **무설치 단일 실행 파일 (`BtFileSync.exe`)** + GitHub 자기교체형 업데이터
- `android/` — Kotlin + Jetpack Compose Android 앱 + GitHub Releases APK 업데이터
- `assets/angel-bt-icon.png` — MyMemo Angel 시리즈 스타일 전용 아이콘
- `.github/workflows/release.yml` — 태그(`v*`) 푸시 시 Windows `.exe`, Android `.apk`, `latest.json` 자동 빌드/릴리즈

## Windows 단일 파일 빌드 및 테스트
```powershell
dotnet test windows/BtFileSync.sln
dotnet publish windows/BtFileSync.App/BtFileSync.App.csproj -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -o dist/windows
```
생성된 `dist/windows/BtFileSync.exe` 1개만 복사하면 설치 없이 바로 실행됩니다.

## Android 빌드
Android Studio에서 `android/` 폴더를 열거나 GitHub Actions(`release.yml`)를 통해 `.apk`를 빌드할 수 있습니다.

# DexPilot

[日本語](../README.md) · [English](../README.en.md) · **한국어** · [简体中文](README.zh-CN.md) · [繁體中文](README.zh-TW.md) · [Русский](README.ru.md) · [Português (Brasil)](README.pt-BR.md) · [Bahasa Indonesia](README.id.md) · [Türkçe](README.tr.md) · [Español](README.es.md)

DexPilot은 Android 17(API 37) 이상 Galaxy 기기용 Vector 모듈입니다. 앱 설치 시 DEX 최적화와 백그라운드 컴파일을 세밀하게 제어해 설치 속도와 실행 성능의 균형을 맞출 수 있습니다. 안정 버전은 [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) 또는 [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest)에서 설치·업데이트할 수 있습니다.

## 설치

Vector(libxposed API 102)에서 모듈을 활성화하고 Android 시스템을 대상으로 선택한 뒤 최초 1회 프레임워크를 다시 불러옵니다. 이후 앱의 **모드** 화면에서 설정을 전환할 수 있습니다.

## 주요 기능

- **고속** — 일반 설치 시 DEX 최적화를 생략하고 이후 최적화는 Android 기본 동작에 맡깁니다. Google Play, 기타 스토어, 로컬 APK, ADB에 적용되며 첫 실행 시간이 길어질 수 있습니다.
- **사전 컴파일 없음** — 설치 시 DEX 최적화와 정기 백그라운드 자동 컴파일을 모두 생략합니다.
- **설치 완료 후 컴파일** — 설치 시 DEX 최적화를 건너뛰고 설치 성공 알림 이후 백그라운드에서 주 DEX를 컴파일합니다. 2건 병렬 처리 중 새 설치가 시작되면 1건을 중단했다가 설치 완료 후 재시도합니다. 코드가 없는 APK는 제외됩니다. CPU 여유와 온도 조건이 충분하면 최대 2건을 병렬 처리하며, 설치 후 CPU 제한은 양쪽 모두에 적용됩니다. Vector 자동 핫 리로드를 선언한 모듈과 수동 핫 리로드가 가능한 API 102 이상 단일 Java 엔트리 모듈은 대기열에서 제외됩니다.
- **앱 목록** — 설치된 앱의 주 ABI DEX 상태를 표시하며 앱 이름·패키지명 검색과 컴파일 상태 필터를 지원합니다. **컴파일**은 해당 앱 주 DEX에 `speed`를 요청하고, **일부·미컴파일 앱 컴파일**은 검색·필터와 무관하게 전체 대상 앱을 일괄 처리합니다. 현재 앱 완료 후 중단할 수 있으며, Android 실행 시간 제한으로 중단된 경우 앱 목록에서 이어서 재개할 수 있습니다.
- **컴파일 알림** — 진행 상황을 실시간 표시합니다. 수동 일괄 컴파일에서는 완료 건수와 현재 앱을 보여 주며 알림에서 현재 앱 완료 후 중단할 수 있습니다. 설치 후 자동 컴파일 중에도 진행 알림이 표시됩니다(알림 권한 필요).
- **저부하 시 등록 가속** — 최근 CPU 사용률에 여유가 있을 때 패키지 등록 중 등록 스레드가 사용할 수 있는 코어를 늘립니다(**모드**에서 활성화).
- **발열 시 설치 대기 생략** — 기기 온도가 높을 때 Samsung이 설치 전에 넣는 최대 10초 대기를 생략합니다(기본 꺼짐).
- **패키지 설정 저장 가속** — 예약된 전체 저장을 등록 저장과 통합하고 등록 시 Intent 필터 색인을 일괄 복사합니다. 저장 중 공유 UID 그룹 ID 재사용과 더불어 구조가 확인된 환경에서는 권한 정보가 동일할 때 직전 저장 결과도 재사용합니다(기본 꺼짐).
- **CPU 제한** — 설치 시, 설치 완료 후, 일괄 컴파일 각각에 대해 기본값 또는 온라인 CPU 코어 수까지 설정할 수 있습니다. 동일한 우선순위 ART 프로파일을 쓰는 Android 작업에도 함께 반영되며, 모든 항목을 기본값으로 돌리면 원래 속성을 복원합니다. 저장된 제한은 모듈이 활성화된 경우 재부팅 후 복원됩니다. 구버전에서 업데이트했다면 기존 CPU 상한 마이그레이션을 위해 앱을 한 번 열어 주세요.
- **Material You** — 스위치로 Material 3 배색을 배경화면 연동 Dynamic Color(켜짐)와 기본 블루 테마(꺼짐) 사이에서 즉시 전환합니다.
- **오픈소스 라이선스** — 앱 본체와 사용 라이브러리의 라이선스를 전체 화면 목록으로 통합 제공하며 이름·라이선스·ID 검색 및 전문 복사를 지원합니다.

## 호환성 및 부트루프 보호

DexKit으로 기능별 후킹 대상을 동적 해결하며 예상 구조가 검증된 기능만 활성화합니다. 고정 기기 체크나 프레임워크 해시 제한 없이 일반 부팅에서는 영구 캐시를 사용하고 OS·펌웨어 업데이트 시에만 재분석합니다. 공용 런타임(`xposed-runtime-kit`)을 통해 크래시 보호와 디옵티마이즈를 제공합니다.

**부트루프 보호**(`SystemServerCrashGuard`)는 `system_server` 부팅이 600초 이내 3회 연속 완료되지 않으면 7개 계열의 모든 훅을 자동 중지합니다. 모듈이나 OS 빌드 업데이트 시 자동 초기화되며, 앱의 **부트루프 보호 → 보호 상태 초기화**로 수동 초기화하면 다음 재부팅 또는 리로드 시 훅이 재개됩니다.

## 지원 언어

앱 UI는 다음 10개 언어를 지원합니다.

- 日本語 / English / 한국어 / 简体中文 / 繁體中文 / Русский / Português (Brasil) / Bahasa Indonesia / Türkçe / Español

Android 13 이상 OS의 앱별 언어 설정(**설정 → 애플리케이션 → DexPilot → 언어**)에서 앱 단위로 언어를 전환할 수 있습니다.

## 요구 사항, 빌드 및 경량화

- **지원 환경** — Android 17(API 37) 이상 64비트 Galaxy 기기(`arm64-v8a`, `minSdk 37` / `targetSdk 37`), Vector(libxposed API 102)
- **root 권한** — 앱 목록과 CPU 제한에는 root 권한이 필요하며 CPU 제한은 `resetprop`을 사용합니다.
- **개발 환경** — Android SDK 37.2, Build Tools 37.0.0, JDK 17 이상
- **경량화** — 릴리스 APK는 R8 코드·리소스 축소와 `arm64-v8a` 전용 빌드, 지원되는 10개 언어 리소스만 포함해 크기를 줄였습니다.

## 라이선스 및 관련 링크

[MIT License](../LICENSE) · [OneUI Mods](https://github.com/OneUI-Mods) · [OneUI Mods Manager](https://github.com/OneUI-Mods/OneUIModsManager) · [GitHub Releases](https://github.com/OneUI-Mods/DexPilot/releases/latest) · [Issues](https://github.com/OneUI-Mods/DexPilot/issues)

## 개발 후원하기

이 프로젝트가 도움이 되었다면 [GitHub Sponsors](https://github.com/sponsors/ryuya0124)를 통해 개발을 후원해 주세요.

[![개발 후원하기](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)

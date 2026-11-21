# 미스킴 호출 (MissKim Wakeword)

"헤이 뮤즈" / "헤이 미스킴" 호출어를 온디바이스(Vosk 한국어 소형 모델)로 감지해 Muse 앱 음성 통화를 자동으로 연결하는 개인용 Android 앱.

- 패키지: com.misskim.wakeword
- 현재 버전: 0.3.4
- 빌드: `build-apk.sh` (JDK 17 필요, Vosk 모델·AAR은 빌드 시 downloads/에서 준비 — 저장소에 포함하지 않음)
- 명세: `SPEC.md`, 검수 기록: `REVIEW.md` 및 review-*.md

## 구성
- `WakeService` — Vosk 기반 호출어 감지 (미끼 문법·구간 판정으로 오인식 억제)
- `CallButtonService` — 접근성 서비스로 통화 버튼 자동 클릭, 통화 종료 시 감지 재개
- `ModelStore` — 모델 파일 관리

서명 키(keystore)와 빌드 산출물(APK)은 저장소에 올리지 않는다.

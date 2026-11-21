# 구조 리뷰 요청 — v0.3.0 통화 버튼 자동 클릭 (접근성 서비스)

## 배경
- 앱: com.misskim.wakeword (Kotlin, 수동 빌드 aapt2+kotlinc+d8, minSdk 31 / targetSdk 34, 삼성 갤럭시 Android 17)
- 현재 동작: Vosk 한국어 모델로 호출어("헤이 뮤즈"/"헤이 미스 킴") 감지 → 대상 앱 com.facebook.aura(Muse) 실행 (직접 실행/전체화면 알림 사다리). 감지는 마이크 포그라운드 서비스(WakeService)가 SpeechService로 상시 수행.
- 새 요구: 호출 감지 후 뮤즈 앱이 열리면 그 안의 **음성 통화 버튼을 자동으로 눌러** 통화가 바로 시작되게.

## 설계안
1. `CallButtonAccessibilityService : AccessibilityService` 신규.
   - WakeService가 감지 성공 시: ① 인식 엔진 정지(마이크 해제 — 통화와 마이크 충돌 방지) ② Prefs에 `auto_call_armed_until = now + 30s` 저장 ③ 대상 앱 실행.
   - 접근성 서비스는 TYPE_WINDOW_STATE_CHANGED/WINDOW_CONTENT_CHANGED에서 패키지가 대상 앱이고 armed 상태일 때만 루트 노드 트리를 탐색해 통화 버튼 후보를 찾아 ACTION_CLICK. 성공하면 disarm + 로그.
   - 후보 매칭: contentDescription/text에 "음성 통화","통화","음성 대화","Voice","Call" 등 포함, 또는 viewIdResourceName에 voice/call 포함, clickable인 노드.
   - 식별 보조: armed 상태에서 처음 보는 화면이면 클릭 가능한 노드 전체(text/desc/id)를 로그에 덤프 (사용자가 로그 캡처를 보내면 실제 버튼 식별자를 확정해 하드코딩 가능).
2. 통화 종료 감지: 대상 앱 창이 사라지면(다른 패키지가 전면에 오면) WakeService에 ACTION_RESUME_AFTER_CALL 인텐트를 보내 인식 엔진을 재시작 (감지 중이었던 경우만).
3. MainActivity: 접근성 설정 화면으로 가는 버튼 + 서비스 활성화 여부 표시 (Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES 파싱).
4. 매니페스트: BIND_ACCESSIBILITY_SERVICE, meta-data 설정 xml (canRetrieveWindowContent=true, eventTypes=windowStateChanged|windowContentChanged|windowsChanged, notificationTimeout=100).

## 리뷰 포인트
1. 이 구조의 치명적 결함이나 더 단순한 대안 (예: 뮤즈 앱의 딥링크/숏컷/인텐트 진입점을 접근성 없이 쓰는 방법 — 단, 폰에 adb로 직접 확인할 수단이 없음).
2. 마이크 인계 타이밍: 엔진 정지 후 앱 실행까지의 순서/지연에서 생길 수 있는 경합.
3. WINDOW_CONTENT_CHANGED 이벤트 폭주로 인한 배터리/성능 문제와 완화책.
4. 잘못된 노드 클릭 위험 (채팅 목록의 다른 버튼 등)과 가드 방법.
5. 삼성 One UI / Android 15+에서 접근성 서비스가 죽거나 제한되는 케이스와 복구.
6. armed 상태를 Prefs 타임스탬프로 공유하는 방식의 문제 (서비스 간 상태 공유 대안).

소스는 같은 폴더 app/src/main/java/com/misskim/wakeword/*.kt 를 직접 읽고 답해줘. 한국어로, 결함 지적 위주로 간결하게.

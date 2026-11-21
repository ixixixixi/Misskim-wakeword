# 미스킴 호출어 앱 — 설계 명세

결정: 2026-11-20 사용자 결정. 뮤즈 앱을 실행하지 않은 상태에서도 "미스킴"이라고 부르면 뮤즈 앱이 뜨게 한다.
안드로이드 상시 호출어 감지는 빅스비·구글 어시스턴트만 시스템 차원에서 허용되므로, 전용 앱이 온디바이스 키워드 스포팅으로 우회한다 (ShiftAlarm·GatePass 패턴의 자작 앱).
구조 리뷰: REVIEW.md (Claude 교차 검증, 2026-11-20 — Porcupine 원안 + Vosk 교체안).

## 목적
- 포그라운드 서비스가 마이크로 호출어를 상시 감지한다.
- 감지하면 진동/소리 피드백 후 대상 앱(기본: 뮤즈 앱)을 포그라운드로 실행한다.

## 호출어 엔진 — Vosk (v0.2.0부터, Porcupine 대체)
- 교체 사유: Porcupine은 AccessKey 발급에 회사 이메일이 필요해 개인이 가입할 수 없었다 (2026-11-20 실측: 개인 Gmail은 "valid company email" 오류로 가입 차단, 소셜 로그인도 동일 요구). Vosk는 계정·키가 전혀 필요 없고 완전 오프라인이다.
- SDK: org.vosk:vosk-android 0.3.75 (AAR) + net.java.dev.jna:jna 5.18.1 (AAR, @aar). 둘 다 Maven Central에서 확보해 libs-aar/에 보관.
- 라이선스: Vosk(Kaldi 기반) **Apache-2.0**, JNA Apache-2.0/LGPL. 모델도 Apache-2.0 (아래 참조).
- 네이티브: libvosk.so(약 10MB)·libjnidispatch.so 모두 ELF LOAD 정렬 0x4000(16KB) 확인 — Android 15+/16KB 페이지 기기 대응.
- 오디오 처리는 전부 온디바이스, 네트워크 불필요. AccessKey 같은 초기화 게이트가 없어 오프라인·재부팅 직후에도 바로 시작된다.

### 모델
- vosk-model-small-ko-0.22 (한국어 소형, 출처: https://alphacephei.com/vosk/models 의 공식 배포본, Apache-2.0). zip 83MB, 압축 해제 시 약 253MB (graph 약 220MB — HCLr.fst + Gr.fst, am/final.mdl, conf/, ivector/).
- APK의 assets/model-ko/ 에 통째로 번들한다. 첫 실행 시 WakeService가 filesDir/model-ko 로 복사하고, 복사가 끝난 뒤에만 버전 마커 파일(.model-version = 모델 ID)을 써서 중간에 죽어도 다음 실행에서 다시 복사한다 (ModelStore).
- 로드: org.vosk.Model(filesDir/model-ko 경로).

### 키워드 스포팅 방식
- Recognizer를 문법 `["미스 킴", "[unk]"]` 로 제한해 생성한다 (Recognizer(Model, 16000f, grammar)).
- **문법을 "미스 킴"(두 단어)으로 쓰는 이유 (실측)**: 모델 어휘에 "미스킴"이라는 단어는 없고 "미스"/"킴"이 따로 있다. 문법에 "미스킴"을 넣으면 Vosk가 `Ignoring word missing in vocabulary` 경고만 남기고 버려서 문법 그래프가 0 arcs가 되고 **영원히 감지가 안 된다** (2026-11-20 PC Python vosk로 동일 모델·문법을 띄워 확인 — "미스 킴"은 5 arcs로 정상 생성, 무음·노이즈 입력에서 전체 구 오탐 없음도 확인).
- org.vosk.android.SpeechService가 마이크(16kHz)를 스트리밍하고, RecognitionListener의 onPartialResult/onResult/onFinalResult JSON에서 text(또는 partial)를 뽑아 공백을 제거한 뒤 "미스킴" 포함 여부로 판정한다. "킴"만 인식된 경우는 발화하지 않는다.
- 부분 결과 기반이라 발화 도중에도 바로 반응한다. 같은 발화에서 partial/final이 중복 발화하지 않게 "한 발화 1회" 플래그(호출어 없는 가설이 오면 재무장) + 쿨다운을 함께 쓴다.
- Porcupine식 감도(sensitivity)는 Vosk 문법 모드에 없지만, Recognizer의 setWords/setPartialWords로 받는 **단어별 신뢰도(conf)에 대한 임계값 설정**으로 대신한다 (기본 0.0=끔, 올리면 오탐 감소·미탐 증가). 리뷰(REVIEW.md Vosk 섹션 §1) 반영.

## 대상 앱
- 기본값: com.facebook.aura (뮤즈 앱 "Muse from Meta"의 Google Play 패키지명 — 공개 리스팅 기준. 실기기에서 다르면 설정에서 교체)
- 설정에서 패키지명 변경 가능. 패키지 가시성: <queries>에 기본 패키지 + MAIN/LAUNCHER 인텐트를 선언.

## 동작 설계
### 감지 서비스 (WakeService)
- 포그라운드 서비스, foregroundServiceType="microphone", 상시 알림에 상태 표시 (모델 복사 중 / 모델 로드 중 / 감지 중 / 마이크 권한 필요 / 오류 내용).
- 모델 복사·Model 로드·Recognizer/SpeechService 생성은 워커 스레드에서, 시작/중지는 @Synchronized로 직렬화한다 (재시작 경합 방지). 인식 콜백은 SpeechService가 메인 스레드로 전달한다.
- 엔진 오류(onError)는 크래시 없이 상태 알림 + 로그로 남긴다.
- 통화·음성녹음·다른 비서 호출 중에는 마이크를 뺏겨 무음이 들어올 수 있다 (오류 아님, 자동 회복) — 실기기 검증 항목.

### 실행 사다리 (Launcher, GatePass 방식 재사용 — 엔진과 무관, v0.1.0 그대로)
1. '다른 앱 위에 표시'(SYSTEM_ALERT_WINDOW) 허용 시 서비스에서 직접 startActivity (백그라운드 실행 제한 예외)
2. 전체화면 알림(full-screen intent) → LaunchTrampolineActivity (화면 켜기·잠금 표시·키가드 해제 요청 후 대상 실행)
3. 탭해야 열리는 고우선순위 알림
- 사용한 경로를 로그에 남긴다.

### 부팅 시 자동 시작
- Android 15+는 BOOT_COMPLETED에서 마이크형 포그라운드 서비스 직접 시작을 막는다 (리뷰 지적). 따라서 부팅 수신자는 서비스를 직접 켜지 않고 "탭하면 호출어 감지 시작" 알림을 띄운다. 탭 → MainActivity가 권한 확인 후 서비스를 시작한다.
- 설정 토글: '부팅 후 시작 알림' ON/OFF (기본 ON).

### 설정 (MainActivity, 코드 UI — GatePass 패턴)
- 엔진 상태 표시: 서비스 상태 / 엔진(Vosk) / 호출어 / 모델 ID와 준비 상태(복사 완료 여부·크기) / 대상 앱
- 대상 앱 패키지명 입력
- 토글: 부팅 후 시작 알림 / 감지 시 진동 / 감지 시 소리
- 쿨다운 슬라이더 0~10초
- 신뢰도 임계값 슬라이더 0.0~0.9 (0이면 끔)
- 감지 시작/중지, 설정 적용(엔진 재시작)
- 권한 바로가기: 마이크 권한 요청, 다른 앱 위에 표시, 배터리 최적화 제외, 전체화면 알림 허용 여부 표시
- 진단 기록 복사 (설정·권한·모델·엔진 상태·이벤트 로그를 한 덩어리로) — GatePass 진단 패턴
- (제거됨: AccessKey 입력, 감도 슬라이더, .ppn/.pv 파일 가져오기 — Vosk라 불필요)

### 로그
- WakeLog: filesDir/wakeword.log, 최근 200줄 유지. 서비스 시작/중지, 모델 복사, 엔진 초기화 결과, 인식 텍스트, 감지, 실행 경로, 오류를 남긴다.

## 권한
- RECORD_AUDIO, FOREGROUND_SERVICE, FOREGROUND_SERVICE_MICROPHONE, POST_NOTIFICATIONS
- VIBRATE, RECEIVE_BOOT_COMPLETED, REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
- SYSTEM_ALERT_WINDOW (실행 사다리 1단계), USE_FULL_SCREEN_INTENT (2단계)
- 배터리: '제한 없음' + 삼성 '절전 상태 앱' 제외가 사실상 필수 (사용자 설정 안내). Vosk는 전용 KWS 대비 상시 CPU를 더 쓰므로 배터리 검증이 특히 중요하다 (REVIEW.md 체크리스트).

## 빌드
- Gradle 없이 수동 빌드 (GatePass build-apk.sh 계승): aapt2 compile/link (앱 리소스만 — vosk/jna AAR에는 병합할 리소스가 없다), kotlinc (cp에 vosk+jna classes.jar), **javac 단계로 생성된 R 클래스 컴파일** (GatePass 0.4.2 NoClassDefFoundError 교훈), d8 (앱+vosk+jna+stdlib), lib/arm64-v8a/{libvosk,libjnidispatch}.so 패키징, 모델을 assets/model-ko/로 zip 추가, zipalign -p 4, 고정 키스토어 서명.
- 패키지: com.misskim.wakeword / minSdk 31 / targetSdk 34
- 스크립트: build-apk.sh (libs-aar/vosk-android-0.3.75.aar, libs-aar/jna-5.18.1.aar, downloads/model/vosk-model-small-ko-0.22 사용)
- APK 크기: 모델 때문에 약 110MB 안팎 (설치 후에는 assets + 복사본으로 저장공간 약 2배를 쓴다).

## 오인식 대책 (v0.2.2, 2026-11-20 실기기 오인식 보고 후)
- 현상: 호출어를 말하지 않았는데 뮤즈가 실행됨 (v0.2.1, 신뢰도 임계값 0.0).
- PC 실측 (TTS 샘플 13종, 동일 모델·문법): 문법 제한 디코딩은 아무 말이나 문법 내 구로 억지 매칭한다 — "아 배고프다 밥 먹자"→"미스 미스 킴"(conf 0.85~1.0), TV 뉴스 문장→호출어 나열, "오늘 날씨 어때"→"뮤즈 헤이". **신뢰도만으로는 못 가른다** (오인식 conf도 1.0이 나옴). 개방형(문법 없음) 디코딩은 주변 말을 실제 단어로 받아쓰므로 구별되지만, 정작 호출어 자체를 "계의 뮤즈" 등으로 잘못 들어 이중 인식기 하드 게이트는 미탐 위험이 커서 채택 안 함.
- 채택한 규칙: ① 부분 결과로는 실행하지 않고 발화 구간 종료(onResult/onFinalResult)에서만 판정 ② 구간 토큰 전체가 호출어 한 종류의 반복만으로 이뤄졌을 때만 실행 (matchSegmentPhrase — 다른 토큰이 섞이면 탈락, 후보는 로그에 남김) ③ 신뢰도 임계값 기본 0.0→0.6 + 0.0 저장값 1회 마이그레이션.
- 대가: 발화가 끝나고 짧은 무음이 잡힌 뒤 실행되므로 반응이 약 0.5~1초 늦어진다. "헤이 뮤즈"만 또렷이 부르고 잠깐 멈추는 사용법을 전제한다 (이어서 말을 붙이면 구간에 섞여 탈락).

## v0.2.3 추가 대책 (2026-11-21, Claude·Codex 검수 채택분 + 실기기 사례)
- 실기기 사례: "헤이 빅스비"라고 했는데 뮤즈가 열림 — 유사 발음이 정확히 호출어 쌍으로 변환되는 유형은 구간·신뢰도 게이트로 못 막음.
- 미끼(filler) 문법: 문법에 "헤이 빅스비"·"헤이 구글"·"오케이 구글"·"헤이 시리"·"헤이 뮤직"·"헤이 문서"·"미스 김"을 경쟁 구로 추가. v0.2.4에서 실기기 사례 "헤이 버스"를 계기로 "헤이 버스"·"헤이 뉴스"·"헤이 무스"·"헤이 주스"·"헤이 케이스" 추가 — TTS 11종 전부 자기 구로 빠지고 긍정 2종 유지 확인. PC 실측(TTS 6종): 미끼 전에는 "헤이 빅스비"→'헤이 미스 킴' 변환, 미끼 후에는 전부 자기 구로 빠지고 "헤이 뮤즈"·"미스 킴"은 그대로 인식됨.
- 구간 규칙 강화: 호출어 정확히 1회만 허용 (반복 나열 탈락).
- 게이트 추가: 부분 이력(구간 도중 3토큰+ 가설이 있었으면 탈락), 타이밍(단어 길이 0.08~1.3초·간격 0.8초·전체 0.25~2.2초), 신뢰도 정보 없는 단어는 임계값 판정에서 통과시키지 않음.
- 세션 가드: 중지·재시작 후 이전 세션 콜백 무시(acceptingResults), onError 백오프 재시작(최대 5회), startForeground 실패 시 크래시 루프 대신 탭 재개 알림.
- 설정 저장 시 엔진·Model 재로드 제거 (값은 판정 시점에 읽음). Launcher: canUseFullScreenIntent API 가드 + 전체화면 알림 contentIntent. 빌드: classes*.dex 전부 포함, 키스토어 없으면 실패, 산출물 필수 항목 검증.

## 미결·검증 과제
- 실기기 검증 (REVIEW.md 체크리스트): 첫 실행 모델 복사 시간, 화면 꺼짐 30분+ 감지, 잠금화면 실행, 통화 중 동작, 8시간 배터리 소모 (Porcupine 대비 증가폭 확인), TV/음악 재생 중 오탐률
- 뮤즈 앱 패키지명 실기기 확인 (기본값 com.facebook.aura가 아니면 설정에서 교체)
- (종료) Picovoice AccessKey·.ppn 과제는 v0.2.0 엔진 교체로 폐기. libs-aar의 Porcupine AAR은 참고용으로만 남긴다.

## v0.3.0 통화 자동 연결 (2026-11-21)
- 사용자 확정 호출어: "헤이 뮤즈"·"헤이 미스 킴" 둘만 (v0.2.7에서 "미스 킴" 단독 제거). v0.2.6 최소 길이 게이트는 실음성 회귀로 v0.2.7에서 해제 — 게이트 기준은 TTS가 아닌 실기기 로그로만 조정한다.
- 접근성 서비스 CallButtonService: 감지 시 30초 무장 → 대상 앱 창에서 통화 버튼 후보(점수제: id voice/call, desc/text 음성통화·통화·voice·call, 종료 계열 제외)를 클릭. 무장 없으면 평소 무간섭.
- 마이크 인계: 감지 즉시 엔진 정지, 통화 종료(대상 앱 이탈) 시 접근성 서비스가 재개 요청, 클릭 실패 시 45초 워치독이 감지 재개.
- 버튼 식별 보조: 무장 중 첫 화면의 클릭 가능 노드를 로그에 덤프 — 실기기 로그로 실제 버튼 식별자를 확정해 매칭을 좁히는 것이 다음 단계.

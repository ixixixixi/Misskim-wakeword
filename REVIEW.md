# Wake-word Launcher: Architecture Review

## 1. Soundness and top risks

The overall design works: a foreground service of microphone type, PorcupineManager, and a settings Activity. Four areas are likely to cause real failures.

**Foreground service mic rules (Android 14+)**
- Declare `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_MICROPHONE`, set `foregroundServiceType="microphone"`, and make sure `RECORD_AUDIO` is granted before calling `startForeground(..., FOREGROUND_SERVICE_TYPE_MICROPHONE)`.
- **Start-on-boot is the riskiest part.** Microphone is a "while-in-use" capability. A microphone-type service started from the background gets a silent mic or a `SecurityException`. Android 15+ explicitly blocks microphone foreground services from `BOOT_COMPLETED`. Plan for auto-start on boot not working as written.

**Background activity launch (BAL)**
- Running a foreground service does **not** let you launch activities from the background.
- Samsung adds its own battery killing on top. Set the app to "Unrestricted" battery and add it to "Never sleeping apps".

**Manual AAR integration**
- Put `classes.jar` on the classpath for both kotlinc and d8, and dex `kotlin-stdlib` too.
- If the AAR contains `res/`, compile it with aapt2 and link with `--extra-packages ai.picovoice.porcupine`. Otherwise you get missing-R crashes at runtime.
- Package `jni/arm64-v8a/*.so` under `lib/arm64-v8a/`. Then either set `android:extractNativeLibs="true"` or store the libraries uncompressed and run `zipalign -P 16` (16 KB page alignment). Use a recent Porcupine release so the `.so` files themselves are 16 KB-aligned.
- Merge the AAR manifest by hand. It is usually just `RECORD_AUDIO`.

**Mic contention**
- Android's concurrent-capture policy gives priority to the foreground app and to calls. During calls, voice recorders, or Bixby/Google Assistant hotword use, you get **silence, not errors**.
- Use the `VOICE_RECOGNITION` audio source.
- Optionally watch `AudioManager.registerAudioRecordingCallback` to show "paused (mic busy)".

## 2. Simpler or more robust alternatives

- **Boot:** don't auto-start the mic. Post a notification on boot that says "Tap to start listening". The tap opens your Activity, which starts the service legitimately.
- **Launch path:** use the `SYSTEM_ALERT_WINDOW` grant instead of full-screen intents (see §3). Android 14 restricts `USE_FULL_SCREEN_INTENT` to call and alarm apps. A full-screen intent also only goes full-screen when the screen is locked or off; otherwise it shows as a heads-up notification.
- **Audio loop:** start with `PorcupineManager`, which handles AudioRecord threading and gives an error callback. Only switch to raw `Porcupine` with your own AudioRecord if you need to detect silence or contention.

## 3. Detection-to-launch path

1. **Package visibility:** add a `<queries>` block for the target package (or MAIN/LAUNCHER). Without it, `getLaunchIntentForPackage()` returns null on API 30+. This is a common silent failure.
2. **Ask the user to grant "Display over other apps" (`SYSTEM_ALERT_WINDOW`).** It is the most dependable BAL exemption for a personal app, including on One UI. Check it with `Settings.canDrawOverlays()` and show a warning in settings if it's missing.
3. On detection, call `startActivity(launchIntent.addFlags(FLAG_ACTIVITY_NEW_TASK))` from the service.
4. **Locked screen:** route through a transparent trampoline Activity that has `setShowWhenLocked(true)`, `setTurnScreenOn(true)`, and `KeyguardManager.requestDismissKeyguard()`. Start the target in the success callback, then `finish()`.
5. **Fallback:** if the launch throws or the target can't be resolved, post a high-priority notification whose PendingIntent opens the target. On Android 14+, opt in with `ActivityOptions.setPendingIntentBackgroundActivityStartMode(MODE_BACKGROUND_ACTIVITY_START_ALLOWED)`.
6. Apply the cooldown before the feedback and launch steps, and debounce so one utterance can't cause a double launch.

## 4. Porcupine specifics

- **Built-in keywords** are English only: ALEXA, AMERICANO, BLUEBERRY, BUMBLEBEE, COMPUTER, GRAPEFRUIT, GRASSHOPPER, HEY_GOOGLE, HEY_SIRI, JARVIS, OK_GOOGLE, PICOVOICE, PORCUPINE, TERMINATOR. "PORCUPINE" or "JARVIS" make good placeholders.
- **Korean `.ppn` needs the Korean model.** Pass `porcupine_params_ko.pv` via `setModelPath()`. Mixing a Korean keyword with the default English model fails at init. The model version must also match the SDK version.
- **Sensitivity** ranges over [0,1] with a default of 0.5. Higher means fewer misses and more false alarms. Expose it per keyword.
- **File placement:** bundle the placeholder in `assets/` (aapt2 `-A`). Recent SDKs resolve asset-relative paths and copy them out. For the `.ppn` supplied later, import it through the Storage Access Framework into `filesDir` and pass the absolute path. Then the keyword can be swapped without rebuilding.
- **AccessKey:** it is validated online at init, while audio processing stays fully offline. Init with no network (for example right after boot) throws `PorcupineActivationException` or one of its variants (Refused, Limit, Throttled). Catch each type, show it in the notification, and retry on `ConnectivityManager` network-available rather than crash-looping. Store the key in app-private prefs, not in `strings.xml`.

## 5. On-device checklist

- [ ] The APK contains `lib/arm64-v8a/libpv_porcupine.so` (`unzip -l`) and it loads with no `UnsatisfiedLinkError`.
- [ ] Detection works with the screen off for more than 30 minutes, and the service survives Doze. Check `dumpsys activity services`.
- [ ] Launch works from the home screen, from another app in the foreground, and from the lock screen. Test with and without the overlay permission.
- [ ] `getLaunchIntentForPackage(target)` is non-null, and the app handles an invalid package name gracefully.
- [ ] Behavior is correct during a phone call, while recording a voice memo, and with Bixby voice wake-up on. Expect silence, then automatic recovery.
- [ ] A cold boot with no network shows a clear status and recovers once connectivity returns.
- [ ] The boot notification flow works on Android 17 / One UI, and the mic privacy indicator shows only while listening.
- [ ] Battery drain over 8 hours is acceptable, with "Unrestricted" battery and "Never sleeping apps" set.
- [ ] The cooldown suppresses re-triggers, and the false-alarm rate at the chosen sensitivity is acceptable with a TV playing.


---

# Vosk 교체 설계 리뷰 (Claude Code CLI 교차 검증, 2026-11-20)

# Vosk 엔진 교체 설계 리뷰

## 0. 가장 먼저 고칠 것: 문법 `"미스킴"`은 지금 상태로는 감지가 안 될 가능성이 높음
`downloads/model`에 받아 둔 모델을 직접 확인했습니다.
- `graph/`에 `HCLr.fst`(182MB)와 `Gr.fst`(48MB)가 있고 `words.txt`는 없습니다. 이 구성은 런타임에 문법을 바꿀 수 있는 형식이라 **문법 모드 자체는 됩니다**.
- `Gr.fst` 안을 바이트로 검색하니 `학교` 772건, `미스` 192건, `킴` 122건이 나왔고 **`미스킴`은 0건**입니다. 한국어 단어가 파일 안에 들어 있으니 어휘 목록도 여기 있다고 보는 게 자연스럽고, 그렇다면 `미스킴`은 어휘에 없는 단어입니다.
- Vosk는 어휘에 없는 문법 단어를 `Ignoring word missing in vocabulary`라는 경고만 남기고 버립니다. 그러면 문법에 `[unk]`만 남아 **영원히 감지가 안 됩니다**. 에러는 나지 않습니다.
- **권장**:
  - 문법을 `["미스 킴", "[unk]"]`처럼 두 단어로 씁니다. 이때 출력 text도 `"미스 킴"`이 되니, 판정할 때는 공백을 모두 지운 뒤 `contains("미스킴")`로 비교합니다.
  - 확정 전에 PC에서 `pip install vosk`로 같은 모델과 문법을 띄워 경고 로그와 실제 인식 결과를 확인합니다. 이 판단은 바이트 검색으로 추정한 것이라 실측이 필요합니다.

## 1. partial 트리거 vs final 트리거
| | partial 트리거 | final 트리거 |
|---|---|---|
| 지연 | 짧음 (발화 중~직후) | 발화가 끝나고 무음 끝점이 잡혀야 나옴 (+0.5~1초 이상, 소음이 계속되면 더 늦음) |
| 오탐 | 높음 (중간 가설이 흔들림) | 상대적으로 낮음 |

- **`[unk]` 닫힌 문법의 특성**: 디코더는 모든 소리를 `미스 킴`이나 `[unk]` 중 하나로 맞춰야 합니다. 그래서 "미스터 김", "이 스킨", TV 소리처럼 음운이 비슷하면 쉽게 키워드로 끌려갑니다. 소형 모델은 `[unk]`가 약해서 이 경향이 더 심합니다. 주변에 음성이 없는 소음 환경에서는 오히려 조용합니다.
- **권장 (혼합 방식)**:
  - 감도 대체: `setWords(true)`를 켜면 final 결과 JSON에 단어별 `conf`가 붙습니다. 이 값에 임계값을 두면 **Porcupine의 sensitivity를 대신할 수 있으니** 설정에서 빼지 말고 "신뢰도 임계값"으로 바꾸는 걸 권합니다.
  - partial로 트리거하려면 안정성 조건을 겁니다. 같은 partial이 N회 연속 나오거나 일정 시간(ms) 이상 유지될 때만 인정합니다.
  - 기본은 "partial로 빨리 반응하고 final의 conf로 검증"하거나, 오탐이 문제가 되면 final만 쓰도록 모드를 고를 수 있게 합니다.
- **이중 발화 문제**: 한 번 말하면 partial과 final이 둘 다 같은 키워드를 냅니다. 쿨다운 3초에만 기대지 말고 "한 발화에서 한 번만 발화"하는 플래그를 둡니다. 감지하면 `recognizer.reset()`으로 상태를 비웁니다.

## 2. 253MB assets 번들 + 첫 실행 복사
- **저장공간이 두 배로 듭니다**: APK 안의 사본과 filesDir 사본이 같이 남아 약 250~500MB를 씁니다. FST 파일은 압축이 잘 안 됩니다.
- **복사 위치와 시점**:
  - 반드시 `startForeground()`를 먼저 부르고 나서 백그라운드 스레드에서 복사합니다. 그렇지 않으면 `ForegroundServiceDidNotStartInTimeException`이 납니다.
  - 복사는 수 초~수십 초 걸리니 알림에 "모델 준비 중"을 표시합니다.
- **무결성**:
  - `model-ko.tmp/`에 복사한 다음 원자적으로 rename합니다.
  - 마지막에 버전 마커(모델 버전과 해시 또는 versionCode)를 씁니다. 마커가 없거나 맞지 않으면 다시 복사합니다. Vosk `StorageService.unpack`이 쓰는 uuid 방식과 같습니다.
  - 앱을 업데이트하면 옛 디렉터리를 지웁니다.
- **위치**: filesDir 대신 `noBackupFilesDir`에 둡니다. 그래야 자동 백업이나 기기 이전에 250MB가 딸려가지 않습니다.
- **대안**:
  - 처음 실행할 때 모델 zip을 내려받으면 APK가 작아집니다. 다만 네트워크가 필요합니다.
  - 또는 개인용이니 `adb push`로 외부 앱 전용 디렉터리에 한 번만 넣어 두는 방법도 있습니다. APK 재설치가 빨라집니다.
- **메모리**: 모델을 로드하면 FST가 상주해 RSS가 수백 MB 늘어납니다. 포그라운드 서비스라도 LMK(저메모리 강제 종료)에 죽을 가능성이 올라가니, 재시작 경로(`START_STICKY`)를 확인해 둡니다.

## 3. 배터리/CPU
- 전용 KWS는 대략 CPU 1~3% 수준입니다. 풀 디코더는 문법을 제한해도 음향 모델(nnet3)이 **매 프레임** 돌아서 한 코어의 10~30%까지 쓸 수 있습니다. 화면이 꺼진 동안의 소모가 가장 큰 리스크입니다.
- **완화책** (효과가 큰 순서):
  1. **VAD 게이트**: SpeechService 대신 AudioRecord를 직접 돌리고, 에너지 또는 WebRTC VAD를 통과한 구간만 `acceptWaveForm`에 넣습니다. 무음 구간은 디코딩하지 않습니다. 발화 앞부분이 잘리지 않게 300~500ms 프리롤 버퍼를 둡니다.
  2. 버퍼를 크게 잡아(예: 0.2~0.4초) 콜백과 JSON 파싱 횟수를 줄입니다.
  3. 무음이 오래 이어지면 주기적으로 `reset()`합니다.
  4. arm64-v8a만 넣습니다.
- 실측 방법: `dumpsys batterystats`와 `top -H`로 스레드별 CPU를 Porcupine 버전과 비교합니다.

## 4. SpeechService 생명주기와 마이크 경합
- **종료 순서**: `speechService.stop()` → `shutdown()` → `recognizer.close()` → `model.close()`. 디코딩 스레드가 끝나기 전에 Recognizer나 Model을 닫으면 네이티브 use-after-free로 크래시가 납니다. Model은 서비스 수명 동안 한 번만 로드합니다.
- **시작 실패**: 생성자가 `IOException`을 던지거나(AudioRecord 초기화 실패) `onError`가 오면 백오프를 두고 재시작합니다. 무한 루프는 막습니다.
- **마이크 경합**:
  - Android 10 이후에는 통화 중이거나 다른 앱이 녹음 중이면 에러 대신 **무음(0)이 들어옵니다(silenced)**. 따라서 장애로 판정하지 말아야 합니다.
  - `AudioManager.registerAudioRecordingCallback`에서 `isClientSilenced()`를 보고 알림에 "일시정지" 상태를 표시합니다.
  - 통화는 `TelephonyCallback`으로 감지해 아예 멈추는 편이 배터리에 유리합니다.
- **실행할 앱이 마이크를 쓰는 경우**: 트리거한 뒤 그 앱이 마이크를 쓰는 동안 이 앱은 일시정지하고, 녹음 콜백이 끝나면 재개합니다.
- **기존 제약 재확인**:
  - Android 15부터 `BOOT_COMPLETED`에서 microphone 타입 포그라운드 서비스를 시작하는 것이 금지됩니다.
  - 백그라운드에서 시작한 마이크 포그라운드 서비스는 while-in-use 제한 때문에 무음만 받습니다.

## 5. 16KB 페이지 / 네이티브 호환성 체크포인트
- `readelf -lW libvosk.so libjnidispatch.so`를 돌려 LOAD 세그먼트의 Align이 **0x4000 이상**인지 확인해야 합니다. 이번에는 명령 승인이 나지 않아 **직접 확인하지 못했습니다**.
  - 정렬이 안 돼 있으면 16KB 기기에서 dlopen이 실패합니다. Android 16에는 호환 모드와 경고 대화상자가 있지만 기대지 않는 게 좋습니다.
- **APK 정렬**: 압축하지 않은 .so를 넣는다면 `zipalign -P 16 -f 4`로 정렬하고 `zipalign -c -P 16 -v 4`로 검증합니다. 아니면 `extractNativeLibs="true"`를 씁니다. **zipalign은 apksigner보다 먼저** 돌려야 합니다.
- **수동 빌드에서 빠뜨리기 쉬운 것**:
  - 두 AAR의 `jni/<abi>/*.so`를 APK의 `lib/<abi>/`로 옮겨야 합니다.
  - JNA AAR에는 mips, armeabi 같은 ABI도 들어 있으니 arm64-v8a만 고릅니다.
  - JNA의 `classes.jar`를 d8 입력에 넣어야 합니다.
  - 셋 중 하나라도 빠지면 `UnsatisfiedLinkError`가 런타임에만 납니다.
- **Android 17**: 이 부분은 제 지식이 확실하지 않으니, 새 targetSdk의 동작 변경 문서에서 포그라운드 서비스와 마이크 관련 항목을 따로 확인하길 권합니다.

## 6. 그 밖에 놓치기 쉬운 것
- **모델 로드 시간**: 로드에 수 초가 걸립니다. 서비스를 시작하자마자 감지된다고 가정하는 코드나 UI 상태가 없는지 봅니다.
- **오탐/미탐 테스트 세트**: 본인 발화 수십 개, 비슷한 단어, TV와 대화 소음을 녹음해 PC의 Python Vosk로 conf 임계값을 오프라인에서 튜닝합니다. 기기에서 반복하는 것보다 훨씬 빠릅니다.
- **발음 변이**: "미쓰 킴"이나 빠른 발화처럼 다르게 들리는 경우에 대비해 문법에 대체 표기를 여러 개 넣는 것도 검토합니다. 각 표기가 어휘에 있는지는 확인해야 합니다.
- **개인정보**: 디버그 로그에 partial text나 오디오를 남기지 않습니다. 상시 녹음 앱이라 로그가 사실상 대화 기록이 됩니다.
- **롤백**: Porcupine 경로를 엔진 인터페이스 뒤에 남겨 두면, 계정 문제가 풀렸을 때나 Vosk 배터리 소모가 감당이 안 될 때 되돌리기 쉽습니다.

**요약**: 0번(어휘에 없는 단어 문제)은 설계의 전제를 깨는 문제라 먼저 PC에서 검증해야 합니다. 배터리는 VAD 게이트가 사실상 필수입니다. 감도 설정은 빼지 말고 word conf 임계값으로 바꾸는 것을 권합니다.

---

## Vosk 리뷰 반영 사항 (검증·적용 결과, 2026-11-20)

- **§0 어휘 문제 — 실측으로 확정하고 v0.2.0에 반영**: Gr.fst 바이트 카운트에서 "미스킴" 0건 / "미스" 474건 / "킴" 224건. PC에 Python vosk를 설치해 동일 모델로 recognizer를 띄우니 `["미스킴", "[unk]"]`은 `Ignoring word missing in vocabulary: '미스킴'` 경고 + 문법 그래프 **0 arcs**(영원히 감지 불가), `["미스 킴", "[unk]"]`은 **5 arcs**로 정상 생성됨을 확인. 무음 3초·노이즈 3초 입력에서 전체 구 오탐 없음(노이즈에서 "킴" 단독 토큰 1회 — 전체 구 요구 판정이 그래서 필요). → WakeService 문법을 `["미스 킴", "[unk]"]`로 교체.
- **§1 신뢰도 임계값 — 반영**: Recognizer에 setWords/setPartialWords를 켜고, 단어별 conf가 있을 때 "미스킴" 구간의 최소 conf가 설정 임계값(0.0~0.9, 기본 0.0=끔) 미만이면 무시하도록 했다. Porcupine 감도의 대체재로 설정 화면에 슬라이더 추가.
- **§1 이중 발화 — 반영 (방식 변경)**: recognizer.reset()은 네이티브 디코딩 스레드와 경합할 수 있어, 콜백 쪽에 "한 발화 1회" 플래그(호출어 없는 가설이 오면 재무장)를 두고 쿨다운과 병행했다.
- **§2 복사 무결성 — 부분 반영**: 복사 완료 후에만 버전 마커를 쓰는 방식이라 중단 시 다음 실행에서 재복사된다. tmp→rename 원자 교체는 미적용. 매니페스트 allowBackup=false라 자동 백업에 모델이 딸려가지 않는다.
- **§5 16KB 정렬 — 직접 확인 완료**: 리뷰어가 명령 승인이 안 돼 못 본 항목. readelf로 libvosk.so·libjnidispatch.so 모두 LOAD Align 0x4000 확인.
- **미반영 (후속 과제)**: §3 VAD 게이트(AudioRecord 직접 구동 + 프리롤 버퍼) — 배터리 실측 후 필요하면 도입. §4 마이크 silenced 상태 표시·통화 감지 일시정지. §2 noBackupFilesDir 이전.
- **빌드 특이사항**: build-tools 34의 d8(R8 8.2.2-dev)이 JNA `CallbackReference$DefaultCallbackProxy`에서 NPE로 죽어, 단독 R8 8.7.18(camsung-build/tools/r8.jar)의 D8으로 교체해 해결. build-apk.sh에 사유를 주석으로 남김.

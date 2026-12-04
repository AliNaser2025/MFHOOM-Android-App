# CODE GRAPH

## NODES
- [N1] app/src/main/java/com/mfhoom/app/MainActivity.kt -> onCreate:L61, onNewIntent:L165, handleDeepLinkIntent:L170, openAccountsSubTab:L178, openHistorySubTab:L182, toggleLanguagePublic:L186, switchToFragment:L190, toggleLanguage:L200, observeTransportStatus:L206, observeVoiceCallBar:L216, restorePersistentVaultOnLaunch:L233, initPythonRuntime:L253
- [N2] app/src/main/java/com/mfhoom/app/InAppUpdateManager.kt -> parseLocalVersionTriple:L58, classifyUpdate:L66, checkForUpdates:L78, showUpdateAvailableDialog:L180, downloadAndInstallUpdate:L201, launchPackageInstaller:L302
- [N3] app/src/main/python/mfhoom_core.py -> init_storage_root:L73, ensure_directories:L93, build_media_format_and_sub_args:L99, _accounts_index_path:L137, get_account_dir:L141, get_account_cookies_path:L148, get_account_profile_dir:L152, load_accounts_index:L156, save_accounts_index:L180, add_account_record:L191, update_account_record:L222, set_active_account:L247
- [N4] app/src/main/java/com/mfhoom/app/WebViewMediaSniffer.kt -> sniffMediaUrl:L39, shouldInterceptRequest:L63, stripGoogleVideoRangeParams:L125, looksLikeDirectMediaStream:L139, isRejectedContentType:L146, isValidMediaFile:L154, downloadDirectWithOkHttp:L200, buildResilientOkHttpClient:L264, lookup:L266
- [N5] app/src/main/java/com/mfhoom/app/DownloadForegroundService.kt -> startDownload:L65, cancelDownload:L97, onCreate:L111, onStartCommand:L117, isRawWebpageUrl:L363, handleDownloadResult:L384, exportStagedFileThreeTier:L489, findLatestFile:L569, buildNotification:L581, createNotificationChannel:L611, onDestroy:L625, onBind:L630
- [N6] app/build.gradle.kts -> verPatch:L3

## EDGES
- Update Flow: [N1]:onResume --> [N2]:onHostResumed --> [N2]:launchInstaller
- YouTube Flow: [N5]:startDownload --> [N3]:extract_info --> (needs_mux: MediaMuxerHelper) | (needs_webview_sniffer: [N4]:sniff --> [N5]:export)

## TASKS
[TODO] T1: Auto-resume APK install after Unknown Sources permission ([N1], [N2])
[TODO] T2: Fix YouTube Requested format is not available ([N3], [N4], [N5])
[TODO] T3: Bump version to 5.5.3 (50503) & verify ([N6])

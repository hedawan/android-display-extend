# AGENTS.md

## 项目定位
- Android 双模块：`:app` 是实际应用（`io.github.jqssun.displayextend`），`:hidden-api-stub` 仅提供隐藏 API 编译桩，以 `compileOnly` 引入，不会打进 APK。
- 应用是纯 Java + XML View + Fragment/Navigation；没有 Kotlin/Compose、DI、ViewModel。新功能沿用现有结构，不要引入第二套 UI/架构。
- `:app` 为 `minSdk 26`、`compileSdk/targetSdk 37`；`:hidden-api-stub` 的 `compileSdk` 是 34。Java source/target 11；Gradle 9.8.1，AGP 9.4.1。
- 核心功能通过 Shizuku 调用 `IWindowManager`、`IDisplayManager`、`IInputManager` 等隐藏服务；只有受管虚拟显示、应用启动等少数路径在没有 Shizuku 时降级到公开 API/MediaProjection/无障碍，分辨率/DPI/旋转/输入绑定等仍需 Shizuku。

## 常用命令
- 使用 wrapper，不要用系统 Gradle：`./gradlew ...`（Windows 用 `gradlew.bat`）。
- Debug 构建：`./gradlew :app:assembleDebug`
- Lint：`./gradlew :app:lintDebug`
- Release 构建：`./gradlew assembleRelease bundleRelease`（与 CI 一致）。
- 当前没有 `app/src/test` 或 `app/src/androidTest`；`test` 任务不会验证业务逻辑。涉及显示、Shizuku、输入的改动需在真机/多显示器环境手工验证。
- 本机 PATH 中没有 `java`，wrapper 启动前必须设置 `JAVA_HOME`；已验证 Android Studio JBR 25 可用：
  `$env:JAVA_HOME='C:\Users\dawan\AppData\Local\Programs\Android Studio\jbr'`
- `gradle/gradle-daemon-jvm.properties` 当前未纳入 Git，它要求 Gradle 守护进程使用 JDK 25；CI checkout 看不到该文件，实际使用 setup-java 的 21。不要假设本地与 CI 的 JDK 一致。

## 关键架构
- `MainActivity` 是主容器，页面导航在 `res/navigation/nav_graph.xml`。`LauncherActivity`、`TouchpadActivity`、`ManagedVirtualDisplayActivity`、`PureBlackActivity`、`AccessibilityConsentActivity` 是副屏/特殊场景的独立 Activity。
- 只有 `MainActivity` 在 `onCreate`/`onResume`/`onDestroy` 维护 `State.currentActivity`；`Pref` 依赖它，`currentActivity` 为空时调用会抛 `IllegalStateException("No context available")`。后台线程或独立 Activity 中不要假设它可用。
- 全局状态集中在 `State`。UI 修改后调用 `State.refreshUI()`；面向用户的运行日志用 `State.log()`（会出现在 Logs 页），不要只写 `android.util.Log`。
- 特权操作通常实现为 `job/Job`，由 `State.startNewJob()` 串行执行；已有 Job 时再次调用会被静默忽略。需要权限、对话框或 ActivityResult 时抛 `YieldException`，在对应回调里调用 `State.resumeJob()`；不要阻塞等待。
- 需要 Shizuku 的 Job 在开头调用 `AcquireShizuku` 并检查 `acquired` 后再继续；Shizuku 未启动时它直接返回 false，已启动但无权限时它请求授权并 yield。
- 访问隐藏系统服务优先走 `shizuku/ServiceUtils`（内部用 `ShizukuBinderWrapper`），调用前检查 `ShizukuUtils.hasPermission()`。启动应用到副屏/虚拟屏优先用 `ServiceUtils.launchPackage`/`launchActivity`。
- 隐藏 API 桩放在 `:hidden-api-stub`，包名/签名需匹配 framework；部分类型用 `@RefineAs`，调用侧用 `Refine.unsafeCast`。`IDisplayManager` 刻意省略了 `set/resetUserPreferredDisplayMode`，由 `ServiceUtils` 反射适配 2/3 参数签名。
- `UserService` 由 Shizuku 在独立进程启动，AIDL 是 `IUserService.aidl`，事务 ID 为手写固定值（`destroy() = 16777114` 是 Shizuku 保留 ID）；新增方法必须使用未占用 ID。改动 AIDL 或 `UserService` 后提升 `versionCode`（`State` 把 `BuildConfig.VERSION_CODE` 作为 user service 版本），并检查 `app/proguard-rules.pro` 的 keep 规则。
- Mirror（`io.github.jqssun.displaymirror`）是可选外部集成，通过 Intent/ContentProvider 调用；修改时保留未安装 Mirror 的降级路径。
- 代码风格：Java 2 空格缩进，私有辅助方法用 `_camelCase`（如 `_updateUI`），公开方法不加下划线。UI 兼容 Android TV；新增 Dialog/窗口用 `TvFocus.attach(...)` 保留 D-pad 焦点高亮。

## 构建与发布注意
- 仓库在 `settings.gradle` 统一配置，启用了 `FAIL_ON_PROJECT_REPOS`；新增依赖仓库必须加到这里，不要在模块 `build.gradle` 写 `repositories {}`。
- `local.properties` 被 gitignore，通常含 `sdk.dir` 和可选签名配置，不要提交。Release 签名只在其中含 `storeFile` 时启用；CI 用 `STORE`/`LOCAL` secrets 生成签名文件和 `local.properties`。
- 发版时同步修改 `app/build.gradle` 的 `versionCode` 和 `versionName`；CI 用 `sed` 提取 `versionName = "x.y.z"`，必须保持该行格式。涉及 AIDL/UserService 的改动若不提升 `versionCode`，Shizuku 可能复用旧版 UserService。
- `.github/workflows/apk.yml` 只在 `release/**`、`v*.*.*` tag 或手动触发时运行；它执行 `assembleRelease bundleRelease` 并发布 GitHub Release 的 APK/AAB。
- `:app` 的 release 开启 minify/shrink（但 `-dontobfuscate`）；改完 Shizuku/AIDL/隐藏 API 相关代码后确认 `proguard-rules.pro` 仍保留必要类。

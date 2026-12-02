/*
 * LuminClass 启动器
 * ---------------------------------------------------------------------------
 * 为什么需要自己写一个：
 *
 * jpackage 生成的 LuminClass.exe 在「路径含非 ASCII 字符」时会直接起不来，
 * 弹出 "Failed to launch JVM"，退出码 2。实测（GitHub Actions，Windows
 * Server 2025 + Temurin 21.0.13）：
 *
 *     C:\...\Temp\plain_dir\LuminClass      -> exit 0
 *     C:\...\Temp\Class Room\LuminClass     -> exit 0   （空格没问题）
 *     C:\...\Temp\教室电脑\LuminClass        -> exit 2   （中文就挂）
 *
 * 这不是小概率事件：per-user 安装落在 %LOCALAPPDATA%，而国内 Windows
 * 用户名基本都是中文，也就是 C:\Users\张三\AppData\Local\LuminClass。
 *
 * 所以这里用全宽字符 API 重写启动过程，并做三件事：
 *   1. 路径全程 wchar_t，classpath 用相对路径 app\*，命令行里不出现中文；
 *   2. 把 java 的 stdout/stderr 重定向到 app.log——javaw 是 GUI 子系统程序，
 *      没有控制台，JVM 里的异常本来会凭空消失，用户只看到「双击没反应」；
 *   3. 双击启动时当看门狗：子进程若在 25 秒内退出，先静默换软件渲染重试一次
 *      （课堂机显卡驱动千奇百怪，Skia 硬件渲染失败是常见死法），
 *      还是不行才弹框，并把日志尾巴一起显示出来。
 *
 * 另外 jpackage 会把 runtime 里的 java.exe / javaw.exe 剥掉，所以打包时需要
 * 从构建用的 JDK 补一份 javaw.exe 进 runtime\bin。
 *
 * 注意：wsprintfW 单次最多输出 1024 个字符，超长文本用 wcscat 拼。
 *
 * 日志：%LOCALAPPDATA%\LuminClassData\launcher.log（追加）
 *       %LOCALAPPDATA%\LuminClassData\app.log     （每次双击覆盖）
 */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>

#define APP_MAIN_CLASS L"com.luminclass.desktop.MainKt"
#define MAX_PATH_LONG  1024
#define CMD_MAX_LEN    32768
#define GUI_TIMEOUT_MS 25000
#define TAIL_BYTES     2400

static BOOL g_cli = FALSE;       /* 带参任务启动（--diag 等）：无人值守，绝不弹框 */
static BOOL g_autostart = FALSE; /* 开机自启：界面不显示，失败也不许弹框 */

/* 只改变启动方式、不带任务的开关。
 *
 * 0.2.11 之前这里是 `lpCmdLine[0] != 0` 就判 CLI，于是「注册表里多带一个
 * --autostart」会把启动器整条推进 CLI 分支：attach 到 explorer 的控制台、
 * 换 java.exe、还要 WaitForSingleObject(INFINITE)——开机后屏幕上多一个黑框，
 * 后台再挂一个永远不退的启动器。所以先把这类开关摘出来，剩下的才算任务。 */
static BOOL isGuiSwitch(const wchar_t *tok, int len)
{
    static const wchar_t *kSwitches[] = {L"--autostart", L"--hidden", L"--software-render"};
    int i;
    for (i = 0; i < 3; i++) {
        int n = (int)wcslen(kSwitches[i]);
        if (len == n && wcsncmp(tok, kSwitches[i], (size_t)n) == 0)
            return TRUE;
    }
    return FALSE;
}

/* 整条命令行是否只由上述开关组成（空命令行也算 GUI 双击启动）。 */
static BOOL guiSwitchOnly(const wchar_t *line)
{
    if (line == NULL)
        return TRUE;
    const wchar_t *p = line;
    while (*p) {
        while (*p == L' ' || *p == L'\t')
            p++;
        if (!*p)
            break;
        const wchar_t *start = p;
        while (*p && *p != L' ' && *p != L'\t')
            p++;
        if (!isGuiSwitch(start, (int)(p - start)))
            return FALSE;
    }
    return TRUE;
}

/* 命令行里是否出现了某个开关（逐 token 精确比对，避免 --autostart-x 被误认）。 */
static BOOL hasSwitch(const wchar_t *line, const wchar_t *name)
{
    if (line == NULL)
        return FALSE;
    int want = (int)wcslen(name);
    const wchar_t *p = line;
    while (*p) {
        while (*p == L' ' || *p == L'\t')
            p++;
        if (!*p)
            break;
        const wchar_t *start = p;
        while (*p && *p != L' ' && *p != L'\t')
            p++;
        if ((int)(p - start) == want && wcsncmp(start, name, (size_t)want) == 0)
            return TRUE;
    }
    return FALSE;
}

static BOOL fileExists(const wchar_t *path)
{
    DWORD attr = GetFileAttributesW(path);
    return attr != INVALID_FILE_ATTRIBUTES && !(attr & FILE_ATTRIBUTE_DIRECTORY);
}

/* 数据目录：%LOCALAPPDATA%\LuminClassData（与安装目录分开，卸载不删录音） */
static BOOL dataDir(wchar_t *out, DWORD cap)
{
    DWORD n = GetEnvironmentVariableW(L"LOCALAPPDATA", out, cap);
    if (n == 0 || n >= cap)
        return FALSE;
    if (out[n - 1] != L'\\')
        wcscat(out, L"\\");
    wcscat(out, L"LuminClassData");
    CreateDirectoryW(out, NULL);
    return TRUE;
}

static HANDLE openLog(const wchar_t *name, BOOL append)
{
    wchar_t path[MAX_PATH_LONG];
    if (!dataDir(path, MAX_PATH_LONG))
        return INVALID_HANDLE_VALUE;
    wcscat(path, L"\\");
    wcscat(path, name);

    SECURITY_ATTRIBUTES sa;
    sa.nLength = sizeof(sa);
    sa.lpSecurityDescriptor = NULL;
    sa.bInheritHandle = TRUE; /* 子进程要接这个句柄 */

    return CreateFileW(path, FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE,
                       &sa, append ? OPEN_ALWAYS : CREATE_ALWAYS,
                       FILE_ATTRIBUTE_NORMAL, NULL);
}

static void appendLog(const wchar_t *text)
{
    HANDLE h = openLog(L"launcher.log", TRUE);
    if (h == INVALID_HANDLE_VALUE)
        return;

    int need = WideCharToMultiByte(CP_UTF8, 0, text, -1, NULL, 0, NULL, NULL);
    if (need > 0) {
        char *buf = (char *)LocalAlloc(LPTR, (SIZE_T)need);
        if (buf != NULL) {
            DWORD wrote = 0;
            WideCharToMultiByte(CP_UTF8, 0, text, -1, buf, need, NULL, NULL);
            WriteFile(h, buf, (DWORD)(need - 1), &wrote, NULL);
            WriteFile(h, "\r\n", 2, &wrote, NULL);
            LocalFree(buf);
        }
    }
    CloseHandle(h);
}

/* 取日志尾巴，塞进弹框——让老师截个图就能定位问题，不用教他找文件。 */
static void logTail(const wchar_t *name, wchar_t *out, DWORD cap)
{
    out[0] = L'\0';
    wchar_t path[MAX_PATH_LONG];
    if (!dataDir(path, MAX_PATH_LONG))
        return;
    wcscat(path, L"\\");
    wcscat(path, name);

    HANDLE h = CreateFileW(path, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE,
                           NULL, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
    if (h == INVALID_HANDLE_VALUE)
        return;

    LARGE_INTEGER size;
    if (!GetFileSizeEx(h, &size) || size.QuadPart == 0) {
        CloseHandle(h);
        return;
    }

    DWORD start = (size.QuadPart > TAIL_BYTES) ? (DWORD)(size.QuadPart - TAIL_BYTES) : 0;
    SetFilePointer(h, (LONG)start, NULL, FILE_BEGIN);

    char buf[TAIL_BYTES + 1];
    DWORD read = 0;
    ReadFile(h, buf, TAIL_BYTES, &read, NULL);
    buf[read] = '\0';
    CloseHandle(h);
    if (read == 0)
        return;

    static wchar_t wide[TAIL_BYTES + 1];
    int got = MultiByteToWideChar(CP_UTF8, 0, buf, (int)read, wide, TAIL_BYTES);
    if (got <= 0)
        got = MultiByteToWideChar(CP_ACP, 0, buf, (int)read, wide, TAIL_BYTES);
    if (got <= 0)
        return;
    wide[got] = L'\0';

    /* 只保留最后若干行，弹框不至于撑爆屏幕 */
    wchar_t *p = wide;
    while (got - (int)(p - wide) > 700) {
        wchar_t *nl = wcschr(p, L'\n');
        if (nl == NULL)
            break;
        p = nl + 1;
    }

    wcscat(out, L"\n\n--- app.log ---\n");
    wcsncat(out, p, cap - wcslen(out) - 1);
}

/* 失败时把 app.log 另存一份，名字直白点，用户回头找得到。 */
static void saveCrashLog(void)
{
    wchar_t src[MAX_PATH_LONG], dst[MAX_PATH_LONG];
    if (!dataDir(src, MAX_PATH_LONG))
        return;
    wcscpy(dst, src);
    wcscat(src, L"\\app.log");
    wcscat(dst, L"\\crash.log");
    CopyFileW(src, dst, FALSE);
}

static int fail(const wchar_t *detail, int code, const wchar_t *tail)
{
    appendLog(detail);

    /* 到底是显卡不行，还是模型/原生库把进程带走了？
     *
     * 这两件事在用户眼里长得一模一样——都是"闪一下就没了"，可处理方式完全不同。
     * 之前一律按显卡问题报，把「模型文件坏了」说成「硬件和软件渲染都没能启动」，
     * 害得排查在显卡上兜了三圈。sherpa 的 C++ 侧发现元数据缺失是直接 exit(-1)，
     * 退出码 0xFFFFFFFF，日志里那行 InitEncoder 就是铁证。 */
    BOOL modelIssue = FALSE;
    if (tail != NULL) {
        if (wcsstr(tail, L"metadata") != NULL || wcsstr(tail, L"InitEncoder") != NULL ||
            wcsstr(tail, L"onnxruntime") != NULL || wcsstr(tail, L"does not exist") != NULL)
            modelIssue = TRUE;
    }
    if ((unsigned)code == 0xFFFFFFFFu || (unsigned)code == 0xC0000005u ||
        (unsigned)code == 0xC000001Du)
        modelIssue = TRUE;

    if (g_autostart)
        saveCrashLog();

    /* 自启是「用户不在电脑前」的场景：弹框只会挡住别人的屏幕，
     * 而且关掉它的动作通常来自下一个路过的人。所以只留证据，不出声音。 */
    if (!g_cli && !g_autostart) {
        saveCrashLog();

        static wchar_t msg[4096];
        wcscpy(msg, L"LuminClass 启动失败。\n\n");

        if (modelIssue) {
            wcscat(msg,
                   L"程序在加载语音模型时被系统直接终止——不是显卡的问题。\n"
                   L"多半是模型文件没下载完整（走代理下 131 MB，断过就容易坏）。\n\n"
                   L"先恢复上课：把下面这个目录改名或删掉，程序会自动退回到上一个模型。\n"
                   L"    %LOCALAPPDATA%\\LuminClassData\\models\\xasr\n\n"
                   L"然后重新打开程序，就可以正常用了。\n"
                   L"想要新模型，进设置页点「重试模型」重新下载。\n");
        } else {
            wcscat(msg, detail);
            wcscat(msg,
                   L"\n\n常见原因：\n"
                   L"1. 程序放在含中文的路径下（桌面、我的文档都是）——\n"
                   L"   请重新安装到 C:\\Program Files\\LuminClass\n"
                   L"2. 安装文件残缺或被杀毒软件拦截——请重新安装\n"
                   L"3. 显卡驱动太旧导致渲染失败——已自动改用软件渲染仍不行\n");
        }

        {
            wchar_t buf[128];
            wsprintfW(buf, L"\n退出码：%u（0x%08X）", (unsigned)code, (unsigned)code);
            wcscat(msg, buf);
        }
        wcscat(msg, L"\n\n日志目录：%LOCALAPPDATA%\\LuminClassData\\");
        if (tail != NULL && tail[0] != L'\0')
            wcsncat(msg, tail, 1500);
        MessageBoxW(NULL, msg, L"LuminClass 启动失败", MB_ICONERROR | MB_OK);
    }
    return code;
}

/* 拼命令行：javaw [JVM 选项] -cp "app\*" 主类 [用户参数]
 *
 * 这里必须自己复刻 jpackage 写进 LuminClass.cfg 的那几个 -D，原因是
 * 我们不读 cfg（读它还得解析 INI，而且路径含中文时更麻烦），直接调 javaw。
 * 漏掉它们的代价是血淋淋的：
 *
 *  -Dskiko.library.path=<app 目录>
 *      jpackage 会把 skiko 的 native 库从 jar 里提出来放进 app\，
 *      然后靠这个属性告诉 skiko 去哪儿找。漏了它就是
 *      UnsatisfiedLinkError: RenderNodeContext_nMake —— 界面直接起不来，
 *      而 `gradle run` 一切正常，因为 Gradle 那边是插件替我们设好的。
 *
 *  -Dcompose.application.configure.swing.globals=true
 *      让 Compose 装配 Swing 的全局设置，缺了容易出现字体/DPI/输入法异常。
 *
 *  -Djpackage.app-path=<启动器 exe>
 *      Startup.exePath() 靠它拿真实 exe；缺了就只能拿到 javaw.exe，
 *      开机自启写进注册表就成了「启动 javaw 但没主类」，等于自启失效。
 *
 * app\* 仍用相对路径 + 工作目录，命令行里不出现中文，
 * 省得再去赌 JVM 对非 ASCII classpath 的解析。 */
static void buildCmd(wchar_t *cmd, const wchar_t *dir, const wchar_t *javaw,
                     const wchar_t *extra)
{
    wcscpy(cmd, L"\"");
    wcscat(cmd, javaw);
    wcscat(cmd, L"\" -Dskiko.library.path=\"");
    wcscat(cmd, dir);
    wcscat(cmd, L"\\app\" -Dcompose.application.configure.swing.globals=true");
    wcscat(cmd, L" -Djpackage.app-path=\"");
    wcscat(cmd, dir);
    wcscat(cmd, L"\\LuminClass.exe\" -cp \"app\\*\" " APP_MAIN_CLASS);
    if (extra != NULL && extra[0] != L'\0') {
        wcscat(cmd, L" ");
        wcscat(cmd, extra);
    }
}

/* Windows 要求 STARTF_USESTDHANDLES 里三个句柄都有效且可继承。
 * 双击启动时没有控制台，GetStdHandle 会返回 NULL，那就把 NUL 给 stdin。 */
static HANDLE openNul(void)
{
    SECURITY_ATTRIBUTES sa;
    sa.nLength = sizeof(sa);
    sa.lpSecurityDescriptor = NULL;
    sa.bInheritHandle = TRUE;
    return CreateFileW(L"NUL", GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE,
                       &sa, OPEN_EXISTING, 0, NULL);
}

/* 硬件渲染翻车一次之后就记住，下次直接软件渲染，不再让老师等 25 秒的空白。 */
static BOOL softwareFlag(void)
{
    wchar_t path[MAX_PATH_LONG];
    if (!dataDir(path, MAX_PATH_LONG))
        return FALSE;
    wcscat(path, L"\\software-render.flag");
    return fileExists(path);
}

static void setSoftwareFlag(void)
{
    wchar_t path[MAX_PATH_LONG];
    if (!dataDir(path, MAX_PATH_LONG))
        return;
    wcscat(path, L"\\software-render.flag");

    HANDLE h = CreateFileW(path, FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE,
                           NULL, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, NULL);
    if (h == INVALID_HANDLE_VALUE)
        return;
    DWORD wrote = 0;
    WriteFile(h, "1", 1, &wrote, NULL);
    CloseHandle(h);
}

/* 「界面确实画出来了」的凭证，由 JVM 侧 markGuiReady() 写。
 *
 * 为什么不能只看退出码：Compose 在组合期遇到异常时只打印一行
 * "Error was captured in composition."，然后把 application 正常结束，
 * 进程退出码是 0。启动器若拿 0 当成功，用户看到的就是「双击一下，
 * 屏幕什么都不变，也没有任何提示」——这句抱怨我们收过两次了。 */
static BOOL guiReady(void)
{
    wchar_t path[MAX_PATH_LONG];
    if (!dataDir(path, MAX_PATH_LONG))
        return FALSE;
    wcscat(path, L"\\gui-ready.flag");
    return fileExists(path);
}

static void clearGuiReady(void)
{
    wchar_t path[MAX_PATH_LONG];
    if (!dataDir(path, MAX_PATH_LONG))
        return;
    wcscat(path, L"\\gui-ready.flag");
    DeleteFileW(path);
}

static BOOL spawn(const wchar_t *dir, wchar_t *cmd, HANDLE out, HANDLE in, PROCESS_INFORMATION *pi)
{
    STARTUPINFOW si;
    ZeroMemory(&si, sizeof(si));
    si.cb = sizeof(si);
    if (out != INVALID_HANDLE_VALUE) {
        si.dwFlags = STARTF_USESTDHANDLES;
        si.hStdInput = (in != INVALID_HANDLE_VALUE) ? in : GetStdHandle(STD_INPUT_HANDLE);
        si.hStdOutput = out;
        si.hStdError = out;
    }
    ZeroMemory(pi, sizeof(*pi));
    /* 不能直接用 cmd：CreateProcessW 允许就地改写命令行 */
    return CreateProcessW(NULL, cmd, NULL, NULL, TRUE, 0, NULL, dir, &si, pi);
}

static void logUnsigned(const wchar_t *prefix, DWORD value)
{
    wchar_t line[128];
    wsprintfW(line, L"%s%u", prefix, (unsigned)value);
    appendLog(line);
}

int WINAPI wWinMain(HINSTANCE hInst, HINSTANCE hPrev, LPWSTR lpCmdLine, int nShow)
{
    (void)hInst;
    (void)hPrev;
    (void)nShow;

    /* --hidden 是 --autostart 的同义写法（手动建快捷方式时更直观），
     * 这里归一成一条往下传，JVM 只管认 --autostart。 */
    g_autostart = hasSwitch(lpCmdLine, L"--autostart") || hasSwitch(lpCmdLine, L"--hidden");
    /* 只有 --autostart/--hidden/--software-render 这类开关时仍走 GUI 分支；
     * 其余参数（--diag、--self-check……）才是真正的命令行任务。 */
    g_cli = !guiSwitchOnly(lpCmdLine);

    wchar_t dir[MAX_PATH_LONG];
    DWORD n = GetModuleFileNameW(NULL, dir, MAX_PATH_LONG);
    if (n == 0 || n >= MAX_PATH_LONG)
        return fail(L"读取自身路径失败", 3, NULL);

    wchar_t *slash = wcsrchr(dir, L'\\');
    if (slash == NULL)
        return fail(L"自身路径不含目录分隔符", 3, NULL);
    *slash = L'\0';

    /* 命令行模式（--diag 之类）要用 java.exe：javaw 是 GUI 子系统，即使父进程
     * 有控制台也不会往里写，System.out 直接是空流。之前 pwsh 里跑 --diag
     * 一行输出都没有，就是卡在这儿。 */
    wchar_t javaw[MAX_PATH_LONG];
    wcscpy(javaw, dir);
    wcscat(javaw, g_cli ? L"\\runtime\\bin\\java.exe" : L"\\runtime\\bin\\javaw.exe");
    if (g_cli && !fileExists(javaw)) {
        // 老包里没带 java.exe，退回 javaw，宁可没有输出也别不跑
        wcscpy(javaw, dir);
        wcscat(javaw, L"\\runtime\\bin\\javaw.exe");
    }

    appendLog(g_cli ? L"[launcher] ---- CLI ----" : L"[launcher] ---- GUI ----");
    {
        static wchar_t line[MAX_PATH_LONG + 64];
        wcscpy(line, L"[launcher] dir=");
        wcscat(line, dir);
        appendLog(line);
        wcscpy(line, L"[launcher] java=");
        wcscat(line, javaw);
        appendLog(line);
    }

    if (!fileExists(javaw))
        return fail(L"缺少 runtime\\bin\\javaw.exe，程序文件不完整，请重新安装", 4, NULL);

    /* 本 exe 是 GUI 子系统，从 pwsh/cmd 启动时不会自动挂上调用方的控制台。
     * 主动 attach 一下，java.exe 的输出才能落到用户眼前那扇窗口里。
     * 双击启动（g_cli 为假）没有控制台，不 attach，免得弹黑框。 */
    if (g_cli)
        AttachConsole(ATTACH_PARENT_PROCESS);

    wchar_t appDir[MAX_PATH_LONG];
    wcscpy(appDir, dir);
    wcscat(appDir, L"\\app");
    if (GetFileAttributesW(appDir) == INVALID_FILE_ATTRIBUTES)
        return fail(L"缺少 app 目录，程序文件不完整，请重新安装", 4, NULL);

    /* 命令行模式：输出直接继承调用方的控制台（检查环境.bat 要看得到），
     * 退出码原样透传——CI 全靠这个判断成败。 */
    if (g_cli) {
        static wchar_t cmd[CMD_MAX_LEN];
        buildCmd(cmd, dir, javaw, lpCmdLine);
        appendLog(cmd);

        PROCESS_INFORMATION pi;
        if (!spawn(dir, cmd, INVALID_HANDLE_VALUE, INVALID_HANDLE_VALUE, &pi)) {
            wchar_t detail[128];
            wcscpy(detail, L"启动 javaw 失败，错误码 ");
            {
                wchar_t num[16];
                wsprintfW(num, L"%u", (unsigned)GetLastError());
                wcscat(detail, num);
            }
            return fail(detail, 2, NULL);
        }
        WaitForSingleObject(pi.hProcess, INFINITE);
        DWORD code = 0;
        GetExitCodeProcess(pi.hProcess, &code);
        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);

        logUnsigned(L"[launcher] child exit=", code);
        return (int)code;
    }

    /* 双击启动：JVM 的输出没有控制台可去，重定向进 app.log（每次覆盖）。 */
    HANDLE appLog = openLog(L"app.log", FALSE);
    HANDLE nul = openNul();

    /* 每次双击都清掉上一次的凭证，否则「上次成功过」会掩盖这次的白屏 */
    clearGuiReady();

    BOOL flag = softwareFlag();
    appendLog(flag ? L"[launcher] 上次用的是软件渲染，本次直接沿用"
                   : L"[launcher] 使用默认渲染器");
    if (g_autostart)
        appendLog(L"[launcher] 开机自启模式：窗口不显示，后台直接开录");

    /* 要传给 JVM 的开关。--autostart 决定窗口初始是否可见，
     * 漏掉的后果就是「开机自动弹出主界面」——这条必须跟着走。 */
    static wchar_t extra[128];
    extra[0] = L'\0';
    if (g_autostart)
        wcscat(extra, L"--autostart");
    if (flag) {
        if (extra[0] != L'\0')
            wcscat(extra, L" ");
        wcscat(extra, L"--software-render");
    }

    static wchar_t cmd[CMD_MAX_LEN];
    buildCmd(cmd, dir, javaw, extra[0] != L'\0' ? extra : NULL);
    appendLog(cmd);

    PROCESS_INFORMATION pi;
    if (!spawn(dir, cmd, appLog, nul, &pi)) {
        if (appLog != INVALID_HANDLE_VALUE)
            CloseHandle(appLog);
        if (nul != INVALID_HANDLE_VALUE)
            CloseHandle(nul);
        return fail(L"启动 javaw 失败，程序文件可能被杀毒软件占用", 2, NULL);
    }

    DWORD wait = WaitForSingleObject(pi.hProcess, GUI_TIMEOUT_MS);
    if (wait == WAIT_TIMEOUT) {
        /* 25 秒还活着：界面已经起来，进程常驻（关窗口只隐藏不退出） */
        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);
        if (appLog != INVALID_HANDLE_VALUE)
            CloseHandle(appLog);
        if (nul != INVALID_HANDLE_VALUE)
            CloseHandle(nul);
        return 0;
    }

    DWORD code = 0;
    GetExitCodeProcess(pi.hProcess, &code);
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    if (appLog != INVALID_HANDLE_VALUE)
        CloseHandle(appLog);

    /* 成功 = 退出码 0 且确实写下了界面就绪标记。
     * 后半句不能省：没有它，Compose 吞掉异常后的 exit 0 会被当成启动成功。 */
    if (code == 0 && guiReady()) {
        appendLog(L"[launcher] 子进程正常退出（已有实例在跑，或用户主动关掉了）");
        if (nul != INVALID_HANDLE_VALUE)
            CloseHandle(nul);
        return 0;
    }

    if (code == 0) {
        appendLog(L"[launcher] 退出码 0 但界面没出来：组合异常被 Compose 吞掉了");
        code = 5;
    } else {
        logUnsigned(L"[launcher] 启动失败，退出码=", code);
    }

    if (flag) {
        /* 已经是软件渲染还起不来，多半与渲染无关，别让老师再等一轮 */
        static wchar_t tail[TAIL_BYTES + 64];
        logTail(L"app.log", tail, TAIL_BYTES);
        if (nul != INVALID_HANDLE_VALUE)
            CloseHandle(nul);
        return fail(L"软件渲染下界面也没能出现。", (int)code, tail);
    }

    appendLog(L"[launcher] 换软件渲染重试一次");
    clearGuiReady();

    HANDLE retryLog = openLog(L"app.log", TRUE);
    static wchar_t retry[CMD_MAX_LEN];
    /* 重试时若把 --autostart 丢了，第二次就会在开机时忽然弹出窗口 */
    buildCmd(retry, dir, javaw, g_autostart ? L"--autostart --software-render" : L"--software-render");
    appendLog(retry);

    PROCESS_INFORMATION pi2;
    if (!spawn(dir, retry, retryLog, nul, &pi2)) {
        if (retryLog != INVALID_HANDLE_VALUE)
            CloseHandle(retryLog);
        if (nul != INVALID_HANDLE_VALUE)
            CloseHandle(nul);
        return fail(L"软件渲染重试也启动不了 javaw", 2, NULL);
    }

    DWORD wait2 = WaitForSingleObject(pi2.hProcess, GUI_TIMEOUT_MS);
    if (wait2 == WAIT_TIMEOUT) {
        appendLog(L"[launcher] 软件渲染启动成功，已记住这个选择");
        setSoftwareFlag();
        CloseHandle(pi2.hThread);
        CloseHandle(pi2.hProcess);
        if (retryLog != INVALID_HANDLE_VALUE)
            CloseHandle(retryLog);
        if (nul != INVALID_HANDLE_VALUE)
            CloseHandle(nul);
        return 0;
    }

    DWORD code2 = 0;
    GetExitCodeProcess(pi2.hProcess, &code2);
    CloseHandle(pi2.hThread);
    CloseHandle(pi2.hProcess);
    if (retryLog != INVALID_HANDLE_VALUE)
        CloseHandle(retryLog);
    if (nul != INVALID_HANDLE_VALUE)
        CloseHandle(nul);

    if (code2 == 0 && guiReady()) {
        appendLog(L"[launcher] 软件渲染重试时子进程正常退出（已有实例）");
        return 0;
    }

    {
        static wchar_t tail[TAIL_BYTES + 64];
        wchar_t detail[320];
        if (code2 == 0)
            wcscpy(detail, L"程序启动了，但界面始终没有出现");
        else {
            wchar_t num[16];
            wcscpy(detail, L"硬件渲染和软件渲染都没能启动（退出码 ");
            wsprintfW(num, L"%u", (unsigned)code2);
            wcscat(detail, num);
            wcscat(detail, L"）");
        }
        logTail(L"app.log", tail, TAIL_BYTES);
        return fail(detail, code2 == 0 ? 5 : (int)code2, tail);
    }
}

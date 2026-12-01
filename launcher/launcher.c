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
 * 换句话说，对相当一部分老师来说，官方安装包装完必然打不开。
 *
 * 所以这里用全宽字符 API 重写启动过程，并做两件事绕开老壳的坑：
 *   1. 路径全程 wchar_t，不用 ANSI；
 *   2. classpath 用相对路径 app\*，命令行里根本不出现中文。
 *
 * 另外 jpackage 会把 runtime 里的 java.exe / javaw.exe 剥掉，所以
 * 打包时需要从构建用的 JDK 补一份 javaw.exe 进 runtime\bin。
 *
 * 排障：任何一步失败都会追加到 %LOCALAPPDATA%\LuminClassData\launcher.log。
 * 命令行模式下（带参数）只写日志不弹框，否则无人值守会卡在对话框上。
 */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>

#define APP_MAIN_CLASS L"com.luminclass.desktop.MainKt"
#define MAX_PATH_LONG  1024
#define CMD_MAX_LEN    32768

static BOOL fileExists(const wchar_t *path)
{
    DWORD attr = GetFileAttributesW(path);
    return attr != INVALID_FILE_ATTRIBUTES && !(attr & FILE_ATTRIBUTE_DIRECTORY);
}

static void appendLog(const wchar_t *text)
{
    wchar_t path[MAX_PATH_LONG];
    DWORD n = GetEnvironmentVariableW(L"LOCALAPPDATA", path, MAX_PATH_LONG);
    if (n == 0 || n >= MAX_PATH_LONG)
        return;

    if (path[n - 1] != L'\\')
        wcscat(path, L"\\");
    wcscat(path, L"LuminClassData");
    CreateDirectoryW(path, NULL);
    wcscat(path, L"\\launcher.log");

    HANDLE h = CreateFileW(path, FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE,
                           NULL, OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL, NULL);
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

/* 双击启动时给用户看一个能读懂的框；命令行模式只落日志，避免卡住调用方。 */
static int fail(const wchar_t *detail, int code, BOOL interactive)
{
    appendLog(detail);
    if (interactive) {
        wchar_t msg[2048];
        wsprintfW(msg,
                  L"LuminClass 启动失败。\n\n%s\n\n"
                  L"常见原因：\n"
                  L"1. 程序放在含中文的路径下（桌面、我的文档都是）——\n"
                  L"   请整个文件夹移到纯英文路径，例如 D:\\LuminClass\n"
                  L"2. 安装文件残缺或被杀毒软件拦截——请重新安装\n\n"
                  L"日志：%%LOCALAPPDATA%%\\LuminClassData\\launcher.log",
                  detail);
        MessageBoxW(NULL, msg, L"LuminClass", MB_ICONERROR | MB_OK);
    }
    return code;
}

int WINAPI wWinMain(HINSTANCE hInst, HINSTANCE hPrev, LPWSTR lpCmdLine, int nShow)
{
    BOOL cli = (lpCmdLine != NULL && lpCmdLine[0] != L'\0');

    wchar_t dir[MAX_PATH_LONG];
    DWORD n = GetModuleFileNameW(NULL, dir, MAX_PATH_LONG);
    if (n == 0 || n >= MAX_PATH_LONG)
        return fail(L"读取自身路径失败", 3, cli);

    wchar_t *slash = wcsrchr(dir, L'\\');
    if (slash == NULL)
        return fail(L"自身路径不含目录分隔符", 3, cli);
    *slash = L'\0';

    wchar_t javaw[MAX_PATH_LONG];
    wcscpy(javaw, dir);
    wcscat(javaw, L"\\runtime\\bin\\javaw.exe");

    {
        wchar_t line[MAX_PATH_LONG + 64];
        wsprintfW(line, L"[launcher] dir=%s", dir);
        appendLog(line);
        wsprintfW(line, L"[launcher] javaw=%s exists=%d", javaw, (int)fileExists(javaw));
        appendLog(line);
    }

    if (!fileExists(javaw))
        return fail(L"缺少 runtime\\bin\\javaw.exe，程序文件不完整，请重新安装", 4, cli);

    wchar_t appDir[MAX_PATH_LONG];
    wcscpy(appDir, dir);
    wcscat(appDir, L"\\app");
    if (GetFileAttributesW(appDir) == INVALID_FILE_ATTRIBUTES)
        return fail(L"缺少 app 目录，程序文件不完整，请重新安装", 4, cli);

    /* javaw -cp "app\*" 主类 [参数...]
     * app\* 是相对路径，配合下面的工作目录，命令行里不会出现中文，
     * 省得再去赌 JVM 对非 ASCII classpath 的解析。 */
    static wchar_t cmd[CMD_MAX_LEN];
    wcscpy(cmd, L"\"");
    wcscat(cmd, javaw);
    wcscat(cmd, L"\" -cp \"app\\*\" " APP_MAIN_CLASS);
    if (cli) {
        wcscat(cmd, L" ");
        wcscat(cmd, lpCmdLine);
    }
    appendLog(cmd);

    STARTUPINFOW si;
    PROCESS_INFORMATION pi;
    ZeroMemory(&si, sizeof(si));
    si.cb = sizeof(si);
    ZeroMemory(&pi, sizeof(pi));

    if (!CreateProcessW(javaw, cmd, NULL, NULL, FALSE, 0, NULL, dir, &si, &pi)) {
        wchar_t detail[MAX_PATH_LONG + 128];
        wsprintfW(detail, L"启动 javaw 失败，错误码 %lu", GetLastError());
        return fail(detail, 2, cli);
    }

    /* 带参数时（--self-check / --transcribe / --session-test …）同步等待，
     * 把子进程退出码原样透传出去——CI 和无头模式都靠这个判断成败。
     * 双击启动则立刻返回，窗口自己活着，不占用调用方。 */
    if (cli) {
        WaitForSingleObject(pi.hProcess, INFINITE);
        DWORD code = 0;
        GetExitCodeProcess(pi.hProcess, &code);
        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);

        wchar_t line[64];
        wsprintfW(line, L"[launcher] child exit=%lu", code);
        appendLog(line);
        return (int)code;
    }

    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    return 0;
}

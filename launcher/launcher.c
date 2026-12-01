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

static void showError(const wchar_t *detail)
{
    wchar_t msg[2048];
    wsprintfW(msg,
              L"LuminClass 启动失败。\n\n%s\n\n"
              L"若是安装文件残缺，请重新安装；\n"
              L"也可以改用便携版（解压后运行 检查环境.bat 看缺什么）。",
              detail);
    MessageBoxW(NULL, msg, L"LuminClass", MB_ICONERROR | MB_OK);
}

int WINAPI wWinMain(HINSTANCE hInst, HINSTANCE hPrev, LPWSTR lpCmdLine, int nShow)
{
    wchar_t dir[MAX_PATH_LONG];
    DWORD n = GetModuleFileNameW(NULL, dir, MAX_PATH_LONG);
    if (n == 0 || n >= MAX_PATH_LONG) {
        showError(L"读取自身路径失败。");
        return 3;
    }

    wchar_t *slash = wcsrchr(dir, L'\\');
    if (slash == NULL) {
        showError(L"自身路径不含目录分隔符。");
        return 3;
    }
    *slash = L'\0';

    wchar_t javaw[MAX_PATH_LONG];
    wcscpy(javaw, dir);
    wcscat(javaw, L"\\runtime\\bin\\javaw.exe");
    if (!fileExists(javaw)) {
        showError(L"缺少 runtime\\bin\\javaw.exe，程序文件不完整，请重新安装。");
        return 4;
    }

    wchar_t appDir[MAX_PATH_LONG];
    wcscpy(appDir, dir);
    wcscat(appDir, L"\\app");
    if (GetFileAttributesW(appDir) == INVALID_FILE_ATTRIBUTES) {
        showError(L"缺少 app 目录，程序文件不完整，请重新安装。");
        return 4;
    }

    /* javaw "app\*" 主类 [参数...]
     * app\* 是相对路径，配合下面的工作目录，命令行里不会出现中文，
     * 省得再去赌 JVM 对非 ASCII classpath 的解析。 */
    static wchar_t cmd[CMD_MAX_LEN];
    wcscpy(cmd, L"\"");
    wcscat(cmd, javaw);
    wcscat(cmd, L"\" -cp \"app\\*\" " APP_MAIN_CLASS);
    if (lpCmdLine != NULL && lpCmdLine[0] != L'\0') {
        wcscat(cmd, L" ");
        wcscat(cmd, lpCmdLine);
    }

    STARTUPINFOW si;
    PROCESS_INFORMATION pi;
    ZeroMemory(&si, sizeof(si));
    si.cb = sizeof(si);
    ZeroMemory(&pi, sizeof(pi));

    if (!CreateProcessW(javaw, cmd, NULL, NULL, FALSE, 0, NULL, dir, &si, &pi)) {
        wchar_t detail[1024];
        wsprintfW(detail, L"启动 javaw 失败，错误码 %lu。\n%s",
                  GetLastError(), javaw);
        showError(detail);
        return 2;
    }

    /* 带参数时（--self-check / --transcribe / --session-test …）同步等待，
     * 把子进程退出码原样透传出去——CI 和无头模式都靠这个判断成败。
     * 双击启动则立刻返回，窗口自己活着，不占用调用方。 */
    if (lpCmdLine != NULL && lpCmdLine[0] != L'\0') {
        WaitForSingleObject(pi.hProcess, INFINITE);
        DWORD code = 0;
        GetExitCodeProcess(pi.hProcess, &code);
        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);
        return (int)code;
    }

    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    return 0;
}

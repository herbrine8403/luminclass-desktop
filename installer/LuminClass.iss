; LuminClass 安装包（Inno Setup）
; ---------------------------------------------------------------------------
; 为什么不用 jpackage 的 exe installer：
;
; jpackage 打包时是自己从 jar 重新生成 app-image 再压安装包的，不读
; createDistributable 的输出。也就是说无论我们怎么改 app-image 里的
; LuminClass.exe，最终安装包里的仍然是它自己那个——而那个壳在中文路径下
; 会直接 "Failed to launch JVM"。
;
; 所以安装包交给 Inno Setup：它只做「把现成的目录拷过去 + 建快捷方式」，
; 不碰启动器，我们能保证装进去的就是 launcher/launcher.c 编出来的那个。
;
; 编译：ISCC.exe installer\LuminClass.iss
; 产物：dist\LuminClass-<版本>-setup.exe

#define AppName        "LuminClass"
#define AppVersion     "0.2.4"
#define AppPublisher   "LuminClass"
#define AppExe         "LuminClass.exe"
#define SourceDir      "..\app\build\compose\binaries\main\app\LuminClass"

[Setup]
; 与旧版 jpackage 包的 upgradeUuid 保持一致，装过旧版的机器会走覆盖升级
AppId={{F323BE15-B947-4E74-8103-8A085E513509}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} {#AppVersion}
AppPublisher={#AppPublisher}
DefaultDirName={autopf}\{#AppName}
DefaultGroupName={#AppName}
DisableProgramGroupPage=yes
; 必须装到纯 ASCII 路径：JDK 的 Windows 启动器在非 ASCII 路径下
; 会报 "could not find java.dll"，程序根本起不来。而 %LOCALAPPDATA%
; 是 C:\Users\<用户名>\AppData\Local，国内用户名基本是中文。
; 所以只能走 Program Files，代价是需要管理员权限。
PrivilegesRequired=admin
OutputDir=..\dist
OutputBaseFilename=LuminClass-{#AppVersion}-setup
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
UninstallDisplayIcon={app}\{#AppExe}
; 安装包自己的图标 + 快捷方式图标，都用启动器那份 ico
SetupIconFile=..\launcher\luminclass.ico
; 升级时如果旧版还在后台跑（本程序关窗口不退出），先关掉再替换文件，
; 否则会装成半套——这正是旧版「Failed to launch JVM」的另一条成因。
CloseApplications=yes
CloseApplicationsFilter=*.exe
RestartApplications=no

; 不引外部语言包：Inno Setup 只随附英文，中文属 unofficial 翻译，
; CI 里不在安装目录中。安装向导就几步，英文够用，别为了翻译把构建搞挂。

[Tasks]
Name: "desktopicon"; Description: "Create a &desktop shortcut"; GroupDescription: "Additional tasks:"

[Files]
Source: "{#SourceDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\{#AppName}"; Filename: "{app}\{#AppExe}"; IconFilename: "{app}\{#AppExe}"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\{#AppExe}"; IconFilename: "{app}\{#AppExe}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#AppExe}"; Description: "运行 {#AppName}"; Flags: nowait postinstall skipifsilent

[UninstallDelete]
; 只删程序目录。课堂录音和模型在 %LOCALAPPDATA%\LuminClassData，
; 不在安装目录里，卸载不会碰它们。
Type: filesandordirs; Name: "{app}"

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
#define AppVersion     "0.2.1"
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
DefaultDirName={localappdata}\Programs\{#AppName}
DefaultGroupName={#AppName}
DisableProgramGroupPage=yes
; per-user 安装，不弹 UAC，教室机器上没有管理员也能装
PrivilegesRequired=lowest
OutputDir=..\dist
OutputBaseFilename=LuminClass-{#AppVersion}-setup
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64
ArchitecturesInstallIn64BitMode=x64
UninstallDisplayIcon={app}\{#AppExe}
; 升级时如果旧版还在后台跑（本程序关窗口不退出），先关掉再替换文件，
; 否则会装成半套——这正是旧版「Failed to launch JVM」的另一条成因。
CloseApplications=yes
CloseApplicationsFilter=*.exe
RestartApplications=no

[Languages]
Name: "cn"; MessagesFile: "compiler:Languages\ChineseSimplified.isl"
Name: "en"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加任务："; Languages: cn
Name: "desktopicon"; Description: "Create a &desktop shortcut"; GroupDescription: "Additional tasks:"; Languages: en

[Files]
Source: "{#SourceDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\{#AppName}"; Filename: "{app}\{#AppExe}"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\{#AppExe}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#AppExe}"; Description: "运行 {#AppName}"; Flags: nowait postinstall skipifsilent

[UninstallDelete]
; 只删程序目录。课堂录音和模型在 %LOCALAPPDATA%\LuminClassData，
; 不在安装目录里，卸载不会碰它们。
Type: filesandordirs; Name: "{app}"

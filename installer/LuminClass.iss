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
#define AppVersion     "0.2.12"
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

; 覆盖安装前先把程序目录清空。
;
; 只靠 ignoreversion 只会覆盖同名文件，删不掉上一个版本多出来的类。真出现过
; 「新 exe + 旧 jar」混着跑的情况：标题栏写着新版本，功能还是老的，查半天。
; 课堂数据在 %LOCALAPPDATA%\LuminClassData，不在这个目录里，清空不会丢东西。
[InstallDelete]
Type: filesandordirs; Name: "{app}\app"
Type: filesandordirs; Name: "{app}\runtime"
Type: files; Name: "{app}\LuminClass.cfg"

[Icons]
Name: "{autoprograms}\{#AppName}"; Filename: "{app}\{#AppExe}"; IconFilename: "{app}\{#AppExe}"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\{#AppExe}"; IconFilename: "{app}\{#AppExe}"; Tasks: desktopicon

[Registry]
; 卸载要把自启项一起删掉，否则开机时 Windows 找不到 exe，
; 会在登录后弹一句「找不到 LuminClass」，看着像中毒。
; 这里只声明「卸载时删除」，值的写入由客户端按配置自己做（见 Startup.apply）。
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: none; ValueName: "LuminClass"; Flags: uninsdeletevalue

[Run]
Filename: "{app}\{#AppExe}"; Description: "运行 {#AppName}"; Flags: nowait postinstall skipifsilent

[UninstallDelete]
; 只删程序目录。课堂录音和模型在 %LOCALAPPDATA%\LuminClassData，
; 不在安装目录里，卸载不会碰它们。
Type: filesandordirs; Name: "{app}"

[Code]
// 早期版本是 jpackage 生成的 exe 安装包，装到 %LOCALAPPDATA%\LuminClass。
// 那个位置和本安装包的 AppId 没有关联，升级时不会被当成「旧版本」清掉，
// 于是机器上同时躺着两套：桌面上那个图标指的还是老的那套，点开自然还是老界面。
// 装之前先把它删掉，只留 %APPDATA% 之外的课堂数据（在 LuminClassData，不受影响）。
procedure CurStepChanged(CurStep: TSetupStep);
begin
  if CurStep = ssInstall then
  begin
    DelTree(ExpandConstant('{localappdata}\LuminClass'), True, True, True);
    DelTree(ExpandConstant('{localappdata}\Programs\LuminClass'), True, True, True);
  end;
end;

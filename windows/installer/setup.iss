; Установщик для Windows 10 и 11. Собирается сценарием build.ps1.

#define Name "МедиаСейф"

[Setup]
AppId={{5E0B6B0C-6C0B-4B8B-9B5D-6D1C0B7E3A41}
AppName={#Name}
AppVersion={#Version}
AppVerName={#Name} {#Version}
AppPublisher=MediaSafe contributors
VersionInfoVersion={#Version}
VersionInfoDescription=Установка программы «{#Name}»
; Программа ставится только для того, кто её запустил, поэтому права администратора не нужны.
PrivilegesRequired=lowest
DefaultDirName={autopf}\MediaSafe
DisableDirPage=yes
DisableProgramGroupPage=yes
DisableReadyPage=yes
DisableWelcomePage=no
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0.19041
OutputDir=..\build
OutputBaseFilename=MediaSafe-Setup
Compression=lzma2/ultra64
SolidCompression=yes
LZMAUseSeparateProcess=yes
CloseApplications=no
WizardStyle=modern
WizardImageFile=pictures\side-*.png
WizardSmallImageFile=pictures\corner-*.png
SetupIconFile=..\src\MediaSafe\Assets\app.ico
UninstallDisplayIcon={app}\MediaSafe.exe
UninstallDisplayName={#Name}

[Languages]
Name: "ru"; MessagesFile: "compiler:Languages\Russian.isl"

[Messages]
WelcomeLabel1={#Name}
WelcomeLabel2=Личный архив фото, видео и файлов. Всё шифруется на этом компьютере, а в вашу закрытую группу Telegram уходит только шифр.%n%nУстановка займёт около минуты.%n%nПрограмма работает через официальный API Telegram, но сама неофициальная: с Telegram она не связана.
WizardSelectTasks=Ярлык
SelectTasksDesc=Что ещё сделать при установке?
SelectTasksLabel2=Отметьте нужное и нажмите «Установить».
FinishedHeadingLabel=Программа установлена
FinishedLabelNoIcons=Найти её можно в меню «Пуск».%n%nПри первом запуске понадобятся ваши api_id и api_hash, держите листок с ними под рукой.
FinishedLabel=Найти её можно на рабочем столе и в меню «Пуск».%n%nПри первом запуске понадобятся ваши api_id и api_hash, держите листок с ними под рукой.
ConfirmUninstall=Удалить программу «%1»? Ваши материалы в Telegram останутся на месте.
UninstalledAll=Программа «%1» удалена.

[Tasks]
Name: "desktop"; Description: "Ярлык программы на рабочем столе"

[InstallDelete]
; От прошлой версии могли остаться библиотеки, которых в новой уже нет.
Type: files; Name: "{app}\*.dll"

[Files]
Source: "..\build\app\*"; DestDir: "{app}"; Flags: recursesubdirs ignoreversion

[Icons]
Name: "{autoprograms}\{#Name}"; Filename: "{app}\MediaSafe.exe"
Name: "{autodesktop}\{#Name}"; Filename: "{app}\MediaSafe.exe"; Tasks: desktop

[Run]
Filename: "{app}\MediaSafe.exe"; Description: "Открыть программу"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "{app}\MediaSafe.exe"; Parameters: "--quit"; Flags: waituntilterminated; RunOnceId: "Quit"

[Code]
function DataFolder: String;
begin
  Result := ExpandConstant('{localappdata}\MediaSafe');
end;

procedure CurPageChanged(CurPageID: Integer);
begin
  if CurPageID = wpSelectTasks then WizardForm.NextButton.Caption := SetupMessage(msgButtonInstall);
end;

{ Работающую программу просим закрыться и ждём: она сотрёт из памяти всё расшифрованное. }
function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  Code: Integer;
begin
  Result := '';
  if FileExists(ExpandConstant('{app}\MediaSafe.exe')) then
    Exec(ExpandConstant('{app}\MediaSafe.exe'), '--quit', '', SW_SHOWNORMAL, ewWaitUntilTerminated, Code);
end;

{ Ключ архива лежит только здесь. Без него и без файла восстановления материалы уже не открыть, поэтому
  спрашиваем дважды, а по умолчанию ничего не трогаем. }
procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
begin
  if (CurUninstallStep <> usPostUninstall) or not DirExists(DataFolder) then Exit;
  if SuppressibleMsgBox('Стереть с этого компьютера ключ архива, вход в Telegram и зашифрованные копии?' + #13#10#13#10 +
    'Если собираетесь поставить программу снова, нажмите «Нет».',
    mbConfirmation, MB_YESNO or MB_DEFBUTTON2, IDNO) <> IDYES then Exit;
  if FileExists(DataFolder + '\key.bin') and (SuppressibleMsgBox('У вас сохранён файл с ключом восстановления или архив открыт на другом устройстве?' + #13#10#13#10 +
    'Если нет, то после удаления ключа открыть ваши материалы не сможет никто, даже вы.' + #13#10#13#10 + 'Стереть ключ?',
    mbError, MB_YESNO or MB_DEFBUTTON2, IDNO) <> IDYES) then Exit;
  DelTree(DataFolder, True, True, True);
end;

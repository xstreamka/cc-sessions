# Уведомление Windows (toast) для CC Sessions. Запускается из DesktopNotifier через powershell -EncodedCommand.
# Вход — переменные окружения: CC_TITLE, CC_TEXT, CC_ACTION (подпись кнопки), CC_ICON (png, может не быть),
# CC_STICKY=1 (не скрывать, пока не закроют), CC_WAIT_MINUTES (сколько ждать клика).
# Выход: строка "default" в stdout — пользователь нажал на уведомление; код 1 — показать не удалось.
# Строка "dismiss" в stdin — убрать уведомление (окно проекта получило фокус).
$ErrorActionPreference = 'Stop'
$wait = 30
if ($env:CC_WAIT_MINUTES) { $wait = [int]$env:CC_WAIT_MINUTES }
try {
    $null = [Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime]
    $null = [Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, ContentType = WindowsRuntime]

    # Свой AppUserModelID для неупакованного приложения: в заголовке уведомления «CC Sessions» и значок плагина
    $appId = 'dev.xstreamka.ccsessions'
    $key = "HKCU:\Software\Classes\AppUserModelId\$appId"
    if (-not (Test-Path $key)) { $null = New-Item -Path $key -Force }
    Set-ItemProperty -Path $key -Name DisplayName -Value 'CC Sessions'
    if ($env:CC_ICON) { Set-ItemProperty -Path $key -Name IconUri -Value $env:CC_ICON }

    function Esc([string]$s) { [System.Security.SecurityElement]::Escape($s) }
    $scenario = ''
    $close = ''
    if ($env:CC_STICKY -eq '1') {
        # reminder висит на экране, пока не нажмут кнопку; системная кнопка «Закрыть» — чтобы было чем убрать
        $scenario = ' scenario="reminder"'
        $close = '<action activationType="system" arguments="dismiss" content=""/>'
    }
    $body = '<toast launch="default"{0}><visual><binding template="ToastGeneric"><text>{1}</text><text>{2}</text></binding></visual>' +
        '<actions><action arguments="default" content="{3}"/>{4}</actions></toast>'
    $xml = New-Object Windows.Data.Xml.Dom.XmlDocument
    $xml.LoadXml(($body -f $scenario, (Esc $env:CC_TITLE), (Esc $env:CC_TEXT), (Esc $env:CC_ACTION), $close))

    $toast = New-Object Windows.UI.Notifications.ToastNotification $xml
    $toast.Tag = [guid]::NewGuid().ToString('N').Substring(0, 16)
    $toast.Group = 'cc-sessions'
    # Когда скрипт перестанет ждать клика, уведомлению в центре уведомлений делать нечего
    $toast.ExpirationTime = [DateTimeOffset]::Now.AddMinutes($wait)
    $null = Register-ObjectEvent -InputObject $toast -EventName Activated -SourceIdentifier cc.activated
    $null = Register-ObjectEvent -InputObject $toast -EventName Dismissed -SourceIdentifier cc.dismissed
    $null = Register-ObjectEvent -InputObject $toast -EventName Failed -SourceIdentifier cc.failed

    $notifier = [Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier($appId)
    $notifier.Show($toast)
} catch {
    [Console]::Error.WriteLine($_.ToString())
    exit 1
}

$stdin = New-Object System.IO.StreamReader ([Console]::OpenStandardInput())
$line = $stdin.ReadLineAsync()
$deadline = [DateTime]::Now.AddMinutes($wait)
$result = $null
while (-not $result -and [DateTime]::Now -lt $deadline) {
    $ev = Wait-Event -Timeout 1
    if ($ev) {
        Remove-Event -EventIdentifier $ev.EventIdentifier
        switch ($ev.SourceIdentifier) {
            'cc.activated' { $result = 'default' }
            # Закрыл сам пользователь; ушло по таймауту в центр уведомлений — ждём дальше, там тоже можно нажать
            'cc.dismissed' { if ([int]$ev.SourceEventArgs.Reason -eq 0) { $result = 'closed' } }
            'cc.failed' { $result = 'failed' }
        }
    }
    if (-not $result -and $line -and $line.IsCompleted) {
        $cmd = $null
        try { $cmd = $line.Result } catch { }
        if ($cmd -eq 'dismiss') { $result = 'dismissed' }
        else { $line = $null } # stdin закрыт (IDE вышла) — уведомление оставляем
    }
}

if ($result -eq 'default') {
    [Console]::Out.WriteLine('default')
    [Console]::Out.Flush()
} elseif ($result -ne 'closed') {
    # Убрали по фокусу или перестали ждать: убрать и с экрана, и из центра уведомлений
    try { $notifier.Hide($toast) } catch { }
    try { [Windows.UI.Notifications.ToastNotificationManager]::History.Remove($toast.Tag, $toast.Group, $appId) } catch { }
}
if ($result -eq 'failed') { exit 1 }
exit 0

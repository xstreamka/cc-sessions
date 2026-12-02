# Уведомление Windows (toast) для CC Sessions. Запускается из DesktopNotifier через powershell -EncodedCommand.
# Вход — переменные окружения: CC_TITLE, CC_TEXT, CC_ACTION (подпись кнопки), CC_ICON (png, может не быть),
# CC_STICKY=1 (не скрывать, пока не закроют), CC_WAIT_MINUTES (сколько ждать клика).
# Выход: строка "default" в stdout — пользователь нажал на уведомление; код 1 — показать не удалось.
# Строка "dismiss" в stdin — убрать уведомление (окно проекта получило фокус).
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$wait = 30
if ($env:CC_WAIT_MINUTES) { $wait = [int]$env:CC_WAIT_MINUTES }
try {
    $null = [Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime]
    $null = [Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, ContentType = WindowsRuntime]

    # Windows PowerShell 5.1 не подписывается на события WinRT (Register-ObjectEvent, AddEventHandler — ошибка).
    # Обработчик на C#: делегат точного типа события через Expressions, подключение через WindowsRuntimeMarshal;
    # события складываются в очередь, её разбирает цикл ниже.
    Add-Type -ReferencedAssemblies System.Core -TypeDefinition @'
using System;
using System.Collections.Concurrent;
using System.Linq;
using System.Linq.Expressions;
using System.Runtime.InteropServices.WindowsRuntime;
using System.Threading;
public class CcToastEvents {
    public readonly ConcurrentQueue<object[]> Queue = new ConcurrentQueue<object[]>();
    public readonly AutoResetEvent Signal = new AutoResetEvent(false);
    public void Add(object name, object args) { Queue.Enqueue(new object[] { name, args }); Signal.Set(); }
    public void Subscribe(object target, Type type, string eventName) {
        var ev = type.GetEvent(eventName);
        var ps = ev.EventHandlerType.GetMethod("Invoke").GetParameters().Select(p => Expression.Parameter(p.ParameterType, p.Name)).ToArray();
        var call = Expression.Call(Expression.Constant(this), GetType().GetMethod("Add"),
            Expression.Constant(eventName, typeof(object)), Expression.Convert(ps[1], typeof(object)));
        var handler = Expression.Lambda(ev.EventHandlerType, call, ps).Compile();
        var add = Delegate.CreateDelegate(typeof(Func<,>).MakeGenericType(ev.EventHandlerType, typeof(EventRegistrationToken)), target, ev.GetAddMethod());
        var remove = Delegate.CreateDelegate(typeof(Action<EventRegistrationToken>), target, ev.GetRemoveMethod());
        typeof(WindowsRuntimeMarshal).GetMethod("AddEventHandler").MakeGenericMethod(ev.EventHandlerType)
            .Invoke(null, new object[] { add, remove, handler });
    }
}
'@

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
    $events = New-Object CcToastEvents
    foreach ($name in 'Activated', 'Dismissed', 'Failed') {
        $events.Subscribe($toast, [Windows.UI.Notifications.ToastNotification], $name)
    }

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
    $null = $events.Signal.WaitOne(1000)
    $item = $null
    while (-not $result -and $events.Queue.TryDequeue([ref]$item)) {
        switch ($item[0]) {
            'Activated' { $result = 'default' }
            # Закрыл сам пользователь; ушло по таймауту в центр уведомлений — ждём дальше, там тоже можно нажать
            'Dismissed' { if ([int]$item[1].Reason -eq 0) { $result = 'closed' } }
            'Failed' { $result = 'failed' }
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

# Install bt-autoswitch for Windows for the current user, or remove it.
#   irm https://raw.githubusercontent.com/pomeranceu/bt-autoswitch/main/windows/install.ps1 | iex
#   & ([scriptblock]::Create((irm .../install.ps1))) -Uninstall
param([switch]$Uninstall, [string]$Address)
$ErrorActionPreference = 'Stop'

$Exe = 'https://github.com/pomeranceu/bt-autoswitch/releases/download/windows/bt-autoswitch.exe'
$Dir = Join-Path $env:LOCALAPPDATA 'bt-autoswitch'
$Bin = Join-Path $Dir 'bt-autoswitch.exe'
$Run = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
$Conf = Join-Path $env:USERPROFILE '.config\bt-autoswitch\config.toml'

Get-Process bt-autoswitch -ErrorAction SilentlyContinue | Stop-Process -Force
if ($Uninstall) {
    Remove-ItemProperty $Run -Name bt-autoswitch -ErrorAction SilentlyContinue
    Remove-Item $Bin -ErrorAction SilentlyContinue
    "bt-autoswitch removed. Settings kept in $Conf"
    return
}

New-Item -ItemType Directory -Force $Dir | Out-Null
Invoke-WebRequest $Exe -OutFile $Bin -UseBasicParsing

if (-not (Test-Path $Conf)) {
    if (-not $Address) {
        # paired Bluetooth devices with their addresses
        $devs = @(Get-PnpDevice -Class Bluetooth -ErrorAction SilentlyContinue | ForEach-Object {
            $a = (Get-PnpDeviceProperty -InstanceId $_.InstanceId -KeyName 'DEVPKEY_Bluetooth_DeviceAddress' -ErrorAction SilentlyContinue).Data
            if ($a) { [pscustomobject]@{ Name = $_.FriendlyName; Address = (($a.ToUpper() -split '(..)' -ne '') -join ':') } }
        } | Sort-Object Address -Unique)
        if (-not $devs) { throw 'No paired Bluetooth devices. Pair the headphones first, then run this again.' }
        for ($i = 0; $i -lt $devs.Count; $i++) { "$($i + 1)) $($devs[$i].Name) $($devs[$i].Address)" }
        $n = [int](Read-Host 'Which headphones (number)?')
        if ($n -lt 1 -or $n -gt $devs.Count) { throw 'Not a number from the list' }
        $Address = $devs[$n - 1].Address
    }
    if ($Address -notmatch '^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$') { throw "Not a Bluetooth address: $Address" }
    New-Item -ItemType Directory -Force (Split-Path $Conf) | Out-Null
    Set-Content $Conf "address = `"$($Address.ToUpper())`"" -Encoding ascii
}

$settings = Get-Content $Conf -Raw
if ($settings -match '(?m)^\s*code\s*=\s*"([^"]+)"') { $code = $Matches[1] }
elseif ($code = (Read-Host 'Code from your other device (Enter to make a new one)').Trim().ToUpper()) {
    Add-Content $Conf "code = `"$code`"" -Encoding ascii
}
else {
    $alphabet = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789'
    $bytes = [byte[]]::new(16); [Security.Cryptography.RandomNumberGenerator]::Fill($bytes)
    $chars = $bytes | ForEach-Object { $alphabet[$_ % 32] }
    $code = (0..3 | ForEach-Object { -join $chars[(4 * $_)..(4 * $_ + 3)] }) -join '-'
    Add-Content $Conf "code = `"$code`"  # type this into the phone app" -Encoding ascii
}

Set-ItemProperty $Run -Name bt-autoswitch -Value "`"$Bin`""
Start-Process $Bin
"bt-autoswitch is running. Settings: $Conf  Log: $(Join-Path $Dir 'log.txt')"
"Code for the phone app: $code"

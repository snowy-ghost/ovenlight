# Stops and removes the ovenlight scheduled task, its binaries (the updater's too) and its
# PATH entry, and the Keep Warm copies.
# Node state, the app list, the updater's state (update.json, updates-off) and the log
# stay, so a reinstall needs no new logins; --purge deletes them too, with the stored API
# credential, the guest records, Pilot Light's records (your phones' notification
# registrations), the feedback inbox and the policy backups (the nodes then stay in your
# tailnet, offline, until you remove them in the admin console).
# Run it from an administrator PowerShell, as install.ps1:
#   powershell -ExecutionPolicy Bypass -File .\uninstall.ps1 [--purge]
# The site's install.ps1 knows this script by its first line: keep it.
$ErrorActionPreference = 'Stop'

$task = 'ovenlight'
$support = Join-Path $env:LOCALAPPDATA 'ovenlight'
$binDir = Join-Path $support 'bin'
$bin = Join-Path $binDir 'ovenlight.exe'
# The connector itself; other ovenlight processes, such as an MCP server, aren't it.
function Running {
  Get-CimInstance Win32_Process -Filter "Name = 'ovenlight.exe'" | Where-Object { $_.ExecutablePath -eq $bin -and $_.CommandLine -like '* run *' }
}

function Fail($message) {
  [Console]::Error.WriteLine($message)
  exit 1
}

$me = [Security.Principal.WindowsIdentity]::GetCurrent()
if (-not ([Security.Principal.WindowsPrincipal]$me).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
  Fail 'uninstall.ps1 needs an administrator PowerShell: right-click PowerShell, choose Run as administrator, and run it again.'
}

# Windows can't delete a binary that runs, such as a coding agent's MCP server.
if (Get-CimInstance Win32_Process -Filter "Name = 'ovenlight.exe'" | Where-Object { $_.ExecutablePath -like "$binDir\*" -and $_.CommandLine -notlike '* run *' }) {
  Fail 'ovenlight is in use outside the connector (by a coding agent''s MCP server, say): close it, then run uninstall.ps1 again'
}

# Never remove another account's connector.
$existing = Get-ScheduledTask -TaskName $task -ErrorAction SilentlyContinue
if ($existing -and (New-Object Security.Principal.NTAccount $existing.Principal.UserId).Translate([Security.Principal.SecurityIdentifier]) -ne $me.User) {
  Fail "the connector here runs as $($existing.Principal.UserId): uninstall it from that account"
}
if ($existing) {
  # First the connector tells Pilot Light's relay to stop watching this computer, which a
  # stop alone leaves watching, so no sleep alert follows. With none running, the command
  # tells it itself. An older connector has nothing to say.
  try { & $bin pilot-light uninstalling --state $support *> $null } catch {}
  Disable-ScheduledTask -TaskName $task | Out-Null # so a minute's try doesn't restart it
  Stop-ScheduledTask -TaskName $task
  Unregister-ScheduledTask -TaskName $task -Confirm:$false
}
for ($i = 0; $i -lt 50 -and (Running); $i++) { Start-Sleep -Milliseconds 200 }

# The PATH entry install.ps1 added, kept as written otherwise.
$envKey = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $true)
$path = [string]$envKey.GetValue('Path', '', 'DoNotExpandEnvironmentNames')
if (($path -split ';') -contains $binDir) {
  $envKey.SetValue('Path', (($path -split ';' | Where-Object { $_ -and $_ -ne $binDir }) -join ';'), 'ExpandString')
}
$envKey.Close()

Remove-Item -Force -ErrorAction SilentlyContinue $bin, (Join-Path $binDir 'ovenlight.old*.exe'), (Join-Path $binDir 'ovenlight.prev.exe'),
  (Join-Path $binDir 'ovenlight.next.exe'), (Join-Path $binDir 'ovenlight.download'), (Join-Path $support 'update-trial.json'),
  (Join-Path $support 'ovenlight.sock'), (Join-Path $support 'ovenlight.lock')
# The copies hold the apps' pages and data as each person saw them, and only a running
# connector ages them out. A reinstall needs none of them.
Remove-Item -Recurse -Force -ErrorAction SilentlyContinue (Join-Path $support 'copies')
Write-Output "removed $task and the Keep Warm copies"

if ($args -contains '--purge') {
  # The log names guests, devices and your login.
  Remove-Item -Recurse -Force $support
  Write-Output 'deleted node state, config, the stored API access token, guest records, Pilot Light''s records (your phones'' notification registrations), the feedback inbox, policy backups, the updater''s record and settings, and logs'
} else {
  Write-Output 'kept on this computer, so a reinstall needs no new logins: your apps'' Tailscale logins, the app list, the stored API access token, guest records, Pilot Light''s records, the feedback inbox, policy backups, the updater''s record and settings, and the log. to delete them too, run this again with --purge'
}
Write-Output 'your tailnet is unchanged: your apps'' nodes and any guests'' devices stay there until you remove them in the Tailscale admin console (Machines)'

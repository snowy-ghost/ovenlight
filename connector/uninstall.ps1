# Stops and removes the ovenlight scheduled task, its binaries (the updater's too) and its
# PATH entry, and the Keep Warm copies.
# Node state, the app list, the updater's state (update.json, updates-off) and the log
# stay, so a reinstall needs no new logins; --purge deletes them too, with the stored API
# credential, the guest records, Pilot Light's records (your phones' notification
# registrations), the feedback inbox, the policy backups and the uninstall script
# install.ps1 keeps under Program Files (the nodes then stay in your tailnet, offline,
# until you remove them in the admin console).
# Run it from an administrator PowerShell, as install.ps1:
#   powershell -ExecutionPolicy Bypass -File .\uninstall.ps1 [--purge]
# The site's install.ps1 knows this script by its first line: keep it.
$ErrorActionPreference = 'Stop'

$task = 'ovenlight'
$support = Join-Path $env:LOCALAPPDATA 'ovenlight'
$binDir = Join-Path $support 'bin'
$bin = Join-Path $binDir 'ovenlight.exe'
# The connector itself and the welcome app it runs from its own binary; other ovenlight
# processes, such as an MCP server, aren't it.
function Running {
  Get-CimInstance Win32_Process -Filter "Name = 'ovenlight.exe'" | Where-Object { $_.ExecutablePath -eq $bin -and ($_.CommandLine -like '* run *' -or $_.CommandLine -like '* welcome --serve*') }
}

function Fail($message) {
  [Console]::Error.WriteLine($message)
  exit 1
}

$me = [Security.Principal.WindowsIdentity]::GetCurrent()
if (-not ([Security.Principal.WindowsPrincipal]$me).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
  Fail 'uninstall.ps1 needs an administrator PowerShell: right-click PowerShell, choose Run as administrator, and run it again.'
}
# A 32-bit PowerShell is given Program Files (x86), not the folder install.ps1 keeps this
# script in.
if ([Environment]::Is64BitOperatingSystem -and -not [Environment]::Is64BitProcess) {
  Fail 'uninstall.ps1 needs the 64-bit PowerShell: open Windows PowerShell, not Windows PowerShell (x86), with Run as administrator, and run it again.'
}

# Windows can't delete a binary that runs, such as a coding agent's MCP server.
if (Get-CimInstance Win32_Process -Filter "Name = 'ovenlight.exe'" | Where-Object { $_.ExecutablePath -like "$binDir\*" -and $_.CommandLine -notlike '* run *' -and $_.CommandLine -notlike '* welcome --serve*' }) {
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
  # tells it itself. An older connector has nothing to say. It runs as .NET starts a program,
  # not by PowerShell's call operator: in a process whose console is gone, PowerShell 7
  # fails the first program it runs that way. What it prints is dropped, and both pipes are
  # read to the end, so it never waits on a full one.
  try {
    $info = New-Object Diagnostics.ProcessStartInfo $bin, ('pilot-light uninstalling --state "{0}"' -f $support)
    $info.UseShellExecute = $false
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    $process = [Diagnostics.Process]::Start($info)
    $errors = $process.StandardError.ReadToEndAsync()
    $null = $process.StandardOutput.ReadToEnd(), $errors.Result
    $process.WaitForExit()
  } catch {}
  Disable-ScheduledTask -TaskName $task | Out-Null # so a minute's try doesn't restart it
  Stop-ScheduledTask -TaskName $task
  Unregister-ScheduledTask -TaskName $task -Confirm:$false
}
for ($i = 0; $i -lt 50 -and (Running); $i++) { Start-Sleep -Milliseconds 200 }
if (Running) { Fail 'The connector is still stopping, so nothing was deleted. Run this again in a moment. If it says this again, restart the PC, then run it again.' }

# The PATH entry install.ps1 added, kept as written otherwise.
$envKey = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $true)
$path = [string]$envKey.GetValue('Path', '', 'DoNotExpandEnvironmentNames')
if (($path -split ';') -contains $binDir) {
  $envKey.SetValue('Path', (($path -split ';' | Where-Object { $_ -and $_ -ne $binDir }) -join ';'), 'ExpandString')
  # Tell Windows the environment changed, as install.ps1 does (see its reason there).
  [Environment]::SetEnvironmentVariable('OvenlightNoSuchVariable', [NullString]::Value, 'User')
}
$envKey.Close()

Remove-Item -Force -ErrorAction SilentlyContinue $bin, (Join-Path $binDir 'ovenlight.old*.exe'), (Join-Path $binDir 'ovenlight.prev.exe'),
  (Join-Path $binDir 'ovenlight.next.exe'), (Join-Path $binDir 'ovenlight.download'), (Join-Path $support 'update-trial.json'),
  (Join-Path $support 'ovenlight.sock'), (Join-Path $support 'ovenlight.lock'),
  (Join-Path $binDir 'LICENSE'), (Join-Path $binDir 'NOTICE'), (Join-Path $binDir 'THIRD_PARTY_NOTICES.txt')
# Remove-Entries removes each item it's given: a link or junction itself, never what it
# leads to, and a folder once emptied the same way. Each item's attributes are read again
# right before it's removed or entered, not taken from the listing, and an item already
# gone is passed over. A read-only one, link or not, is made writable first, as
# Remove-Item -Force does: setting attributes acts on a link's own entry, never on what it
# leads to, and only ReadOnly is cleared.
function Remove-Entries($items) {
  foreach ($item in $items) {
    $item.Refresh()
    $attributes = $item.Attributes
    if ([int]$attributes -eq -1) { continue }
    if ($attributes -band [IO.FileAttributes]::ReadOnly) { $item.Attributes = $attributes -band -bnot [IO.FileAttributes]::ReadOnly }
    if ($attributes -band [IO.FileAttributes]::Directory) {
      if (-not ($attributes -band [IO.FileAttributes]::ReparsePoint)) { Remove-Entries (Get-ChildItem -Force -LiteralPath $item.FullName) }
      [IO.Directory]::Delete($item.FullName)
    } else { [IO.File]::Delete($item.FullName) }
  }
}
# The state folder can hold more than the connector's files, most easily when it's a link to
# a folder of yours: an app's project, say. So this deletes only what the connector writes,
# by name, and a folder only once that leaves it empty. A link at one of the names inside
# goes itself, never what it leads to. One in place of a folder inside stays, and is named
# when it may hold what the connector wrote. The lists name every file and folder it writes, as
# uninstall.sh's do (TestPurgeKnowsWhatTheConnectorWrites).
$savedFiles = 'config.json', 'credentials.json', 'commands.json', 'keep-warm.json', 'unpublished.json', 'sharing.json', 'groups.json', 'mailbox.json',
  'push.json', 'pilot-light.json', 'pilot-counts.json', 'update.json', 'update-trial.json'
$stateNames = 'updates-off', 'ovenlight.sock', 'ovenlight.lock', 'ovenlight.log', 'ovenlight.log.1', 'ovenlight.stderr.log'
$binNames = 'ovenlight.exe', 'ovenlight.new.exe', 'ovenlight.old*.exe', 'ovenlight.prev.exe', 'ovenlight.next.exe', 'ovenlight.download',
  'LICENSE', 'NOTICE', 'THIRD_PARTY_NOTICES.txt'
$appLogs = '[a-z0-9]*.log', '[a-z0-9]*.log.1', '[a-z0-9]*.pid'
$backups = '[0-9]*T*Z.hujson', '[0-9]*T*Z.hujson.pending', '[0-9]*T*Z.hujson.replaced', '.[0-9]*T*Z.hujson.pending-*'
$certs = '*.ts.net.crt*', '*.ts.net.key*', 'acme-account.key.pem*' # Tailscale's
$screenshots = '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f].png'
# Test-Folder is whether a path is a folder itself, not a link to one.
function Test-Folder($path) {
  $item = Get-Item -Force -LiteralPath $path -ErrorAction SilentlyContinue
  $item -and ($item.Attributes -band [IO.FileAttributes]::Directory) -and -not ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)
}
function Remove-Empty($path) {
  if ([IO.Directory]::GetFileSystemEntries($path).Count -eq 0) { Remove-Entries (Get-Item -Force -LiteralPath $path) }
}
# Remove-Named deletes the files in a folder that a pattern names.
function Remove-Named($path, $patterns) {
  foreach ($item in Get-ChildItem -Force -LiteralPath $path) {
    if (@($patterns | Where-Object { $item.Name -like $_ }).Count -and -not (Test-Folder $item.FullName)) { Remove-Entries $item }
  }
}
function Remove-Folder($path, $patterns) {
  if (Test-Folder $path) {
    Remove-Named $path $patterns
    Remove-Empty $path
  }
}
# Write-Link says that a link stays, with what may still be in the folder it leads to, and
# sets $linked.
$linked = $false
function Write-Link($path, $what) {
  $item = Get-Item -Force -LiteralPath $path -ErrorAction SilentlyContinue
  if ($item -and ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
    $script:linked = $true
    Write-Output ('"{0}" is a link to another folder, so nothing in it was deleted. It may still hold {1}. To finish, delete them yourself.' -f $path, $what)
  }
}
# Remove-Copies deletes a state folder's Keep Warm copies.
function Remove-Copies($folder) {
  $path = Join-Path $folder 'copies'
  Write-Link $path 'the Keep Warm copies'
  if (-not (Test-Folder $path)) { return }
  foreach ($app in Get-ChildItem -Force -LiteralPath $path) {
    Write-Link $app.FullName 'the Keep Warm copies'
    if (-not (Test-Folder $app.FullName)) { continue }
    # First, since left beside no copies it would say that each person's was taken away.
    Remove-Named $app.FullName @('made', '.made-*')
    foreach ($name in 'bodies', 'members') {
      $part = Join-Path $app.FullName $name
      Write-Link $part 'the Keep Warm copies'
      if (Test-Folder $part) { Remove-Entries (Get-Item -Force -LiteralPath $part) }
    }
    Remove-Empty $app.FullName
  }
  Remove-Folder $path @('CACHEDIR.TAG', '.CACHEDIR.TAG-*')
}
function Remove-State($folder) {
  # Each saved file goes with its lock, the copy put aside when it was damaged, and what a
  # save cut short leaves.
  Remove-Named $folder ($stateNames + ($savedFiles | ForEach-Object { $_, "$_.lock", "$_.damaged", "$_.bad", ".$_-*" }))
  $nodes = Join-Path $folder 'nodes'
  Write-Link $nodes 'your apps'' logins'
  if (Test-Folder $nodes) {
    foreach ($node in Get-ChildItem -Force -LiteralPath $nodes) {
      Write-Link $node.FullName 'your apps'' logins'
      if (-not (Test-Folder $node.FullName)) { continue }
      $nodeCerts = Join-Path $node.FullName 'certs'
      Write-Link $nodeCerts 'your apps'' certificates'
      # Tailscale's own files are there too, under names of its choosing. An unpublished app
      # leaves only its certificates.
      $written = 'tailscaled.state', 'backend.log' | Where-Object { Test-Path -LiteralPath (Join-Path $node.FullName $_) }
      if ($written) {
        Remove-Entries @(Get-ChildItem -Force -LiteralPath $node.FullName | Where-Object { $_.Name -ne 'certs' -or (Test-Folder $_.FullName) })
      } else { Remove-Folder $nodeCerts $certs }
      Remove-Empty $node.FullName
    }
    Remove-Empty $nodes
  }
  $null = Remove-Copies $folder # what it says was said above
  Remove-Folder (Join-Path $folder 'bin') $binNames
  Write-Link (Join-Path $folder 'logs') 'your apps'' logs'
  Remove-Folder (Join-Path $folder 'logs') $appLogs
  Write-Link (Join-Path $folder 'policy-backups') 'your policy backups'
  Remove-Folder (Join-Path $folder 'policy-backups') $backups
  Write-Link (Join-Path $folder 'feedback') 'your feedback screenshots'
  Remove-Folder (Join-Path $folder 'feedback') $screenshots
}
# The copies hold the apps' pages and data as each person saw them, and only a running
# connector ages them out. A reinstall needs none of them. One that can't be removed
# doesn't stop the uninstall, and the line names the copies only once they're gone.
$copies = Join-Path $support 'copies'
$copiesLeft = $false
try { Remove-Copies $support } catch { $copiesLeft = $true }
if ($copiesLeft) {
  Write-Output "removed $task"
  Write-Output ('couldn''t delete all the Keep Warm copies, so "{0}" stays: delete it yourself to finish' -f $copies)
} elseif ($linked) {
  Write-Output "removed $task"
} else {
  Write-Output "removed $task and the Keep Warm copies"
}

if ($args -contains '--purge') {
  # The log names guests, devices and your login. The state folder's own name is followed,
  # as the connector follows it, so what it keeps in a moved one goes too. A state folder
  # already gone leaves only the kept script to remove.
  # A link at the state folder's name is read for the folder it leads to (Target is a list
  # in Windows PowerShell, a string in PowerShell 7). Windows gives a share as UNC\..., a
  # volume by its name as Volume{...}\..., and a folder from the link's own drive root with
  # one leading \. Any other relative one is from the link's own folder. The listing through
  # the link decides whether that folder was reached: when it's refused while that folder is
  # there, the folder couldn't be read; when it fails in any other way, or comes back empty
  # while that folder isn't found, it couldn't be reached. Either way nothing in it is deleted and
  # only the link goes. Test-Path reads a link's own entry, so a link that leads nowhere
  # passes it.
  $unreached = $false
  $denied = $false
  $targetKnown = $false
  $left = $false
  $linked = $false
  if (Test-Path -LiteralPath $support) {
    $state = Get-Item -Force -LiteralPath $support
    $isLink = [bool]($state.Attributes -band [IO.FileAttributes]::ReparsePoint)
    $leadsTo = $support
    $via = ''
    if ($isLink) {
      $leadsTo = try {
        $to = [string]$state.Target
        if ($to -like 'UNC\*') { '\\' + $to.Substring(4) }
        elseif ($to -like 'Volume{*') { '\\?\' + $to }
        elseif ($to -match '^\\(?!\\)') { [IO.Path]::GetPathRoot($support).TrimEnd('\') + $to }
        elseif ($to) { [IO.Path]::Combine([IO.Path]::GetDirectoryName($support), $to) }
      } catch { $null }
      $targetKnown = [bool]$leadsTo
      $inside = try { @(Get-ChildItem -Force -LiteralPath $support) } catch [UnauthorizedAccessException] { $denied = $true } catch [IO.IOException] { $unreached = $true } catch { $unreached = $true }
      $found = $targetKnown -and (Test-Path -LiteralPath $leadsTo)
      if ($denied -and -not $found) { $denied = $false; $unreached = $true }
      elseif (-not ($denied -or $unreached) -and $inside.Count -eq 0 -and $targetKnown -and -not $found) { $unreached = $true }
      if ($targetKnown) { $via = ', which "{0}" leads to' -f $support }
      if (-not $leadsTo) { $leadsTo = $support }
    }
    if (-not ($denied -or $unreached)) {
      Write-Output ('deleting what the connector keeps in "{0}"{1}' -f $leadsTo, $via)
      try { Remove-State $support } catch { $left = $true }
      $others = [IO.Directory]::GetFileSystemEntries($support).Count -ne 0
      if ($left) {
        Write-Output ('couldn''t delete all of it, so "{0}" stays. It may still hold your access token and your apps'' logins.' -f $leadsTo)
      } elseif ($linked) {
        # The folder stays, with the link in it, named above.
      } elseif ($others) {
        Write-Output ('other files stay in "{0}": the connector didn''t write them' -f $leadsTo)
      } elseif ($targetKnown) { try { [IO.Directory]::Delete($leadsTo) } catch {} }
    }
    if ($isLink) { Remove-Entries $state } elseif (-not ($left -or $others)) { Remove-Empty $support }
  }
  # Last, once the rest is gone, the uninstall script install.ps1 keeps, with what an
  # interrupted refresh leaves beside it, then its folder once empty. A folder this script
  # runs from as the current one stays, empty. The last line names the script only once
  # it's gone.
  $programFiles = [Environment]::GetFolderPath('ProgramFiles')
  $keptScript = $null
  $keptStays = $false
  if ([IO.Path]::IsPathRooted($programFiles)) {
    $kept = Join-Path $programFiles 'Ovenlight Connector'
    $keptScript = Join-Path $kept 'uninstall.ps1'
    Remove-Item -Force -ErrorAction SilentlyContinue -LiteralPath $keptScript, (Join-Path $kept 'uninstall.ps1.next'), (Join-Path $kept 'ovenlight.download')
    try { [IO.Directory]::Delete($kept) } catch {
      $keptStays = -not (Test-Path -LiteralPath $keptScript) -and [IO.Directory]::Exists($kept) -and [bool][IO.Directory]::GetFileSystemEntries($kept)
    }
  }
  $scriptGone = $keptScript -and -not (Test-Path -LiteralPath $keptScript)
  if ($denied) {
    Write-Output ('the state folder was a link to "{0}", which couldn''t be read, so nothing in it was deleted, only the link: delete that folder yourself to remove the connector''s data' -f $leadsTo)
  } elseif ($unreached) {
    if ($targetKnown) {
      Write-Output ('the state folder was a link to "{0}", which couldn''t be reached, so nothing in it was deleted, only the link: if that folder comes back, delete it yourself to remove the connector''s data' -f $leadsTo)
    } else {
      Write-Output ('the state folder "{0}" was a link to a folder that couldn''t be reached, so nothing in it was deleted, only the link: if that folder comes back, delete it yourself to remove the connector''s data' -f $leadsTo)
    }
  } elseif ($left) {
    # What couldn't be deleted stopped the rest, and is named above.
  } elseif ($linked) {
    Write-Output 'deleted the connector''s other data on this computer'
  } elseif ($scriptGone) {
    Write-Output 'deleted node state, config, the stored API access token, guest records, Pilot Light''s records (your phones'' notification registrations), the feedback inbox, policy backups, the updater''s record and settings, logs, and the uninstall script'
  } else {
    Write-Output 'deleted node state, config, the stored API access token, guest records, Pilot Light''s records (your phones'' notification registrations), the feedback inbox, policy backups, the updater''s record and settings, and logs'
  }
  if ($keptScript -and -not $scriptGone) { Write-Output ('couldn''t delete the uninstall script in "{0}": to finish, delete that folder in an administrator PowerShell' -f $kept) }
  if ($keptStays) { Write-Output ('kept "{0}", since it holds something other than the uninstall script' -f $kept) }
} else {
  Write-Output 'kept on this computer, so a reinstall needs no new logins: your apps'' Tailscale logins, the app list, the stored API access token, guest records, Pilot Light''s records, the feedback inbox, policy backups, the updater''s record and settings, and the log. to delete them too, run this again with --purge'
}
Write-Output 'your tailnet is unchanged: your apps'' nodes and any guests'' devices stay there until you remove them in the Tailscale admin console (Machines)'
Write-Output 'If you have Pilot Light, uninstalling doesn''t cancel it. Cancel it in the store you bought it from.'
# An app removed there wouldn't come back by itself with a reinstall.
if ($args -contains '--purge') { Write-Output 'To take the apps off your phone too, touch and hold each one and choose Remove App.' }

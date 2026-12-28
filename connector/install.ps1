# Installs the Ovenlight connector and runs it in the background as the scheduled task
# "ovenlight": from startup, as you, whether or not anyone is signed in. Its logon type is
# S4U, so Windows stores no password. A work, school or domain account gets a task that
# runs while it's signed in instead (see $local). From a release, it installs the
# ovenlight.exe next to this script; in the source tree, it builds one.
# Safe to run again: it rebuilds, reinstalls and restarts. Node state, the app list and
# the updater's state are kept.
#
# Run it from an administrator PowerShell, signed in as the account that will own the
# apps: only an administrator can register a task that runs with nobody signed in or
# with administrator rights.
#   powershell -ExecutionPolicy Bypass -File .\install.ps1
#
# The site's install.ps1 knows this script by its first line: keep it.
$ErrorActionPreference = 'Stop'

function Fail($message) {
  [Console]::Error.WriteLine($message)
  exit 1
}

# Runs a program as .NET starts one, not by PowerShell's call operator: in a process whose
# console is gone, PowerShell 7 fails the first program it runs that way, while it saves
# the console's mode. The program writes its error output to this script's own itself, so
# Go's UTF-8 reaches a console as text and a pipe or a file as UTF-8, whatever the code
# page. It runs in this script's current folder, as the call operator's would. What it
# prints is returned, and $LASTEXITCODE is its exit code. Only its output is a pipe, read
# to the end, so it never waits on one nothing reads. A program Windows won't start throws.
function Invoke-Program($file, $arguments) {
  $info = New-Object Diagnostics.ProcessStartInfo $file, $arguments
  $info.UseShellExecute = $false
  $info.WorkingDirectory = (Get-Location -PSProvider FileSystem).ProviderPath
  $info.RedirectStandardOutput = $true
  $process = [Diagnostics.Process]::Start($info)
  $output = $process.StandardOutput.ReadToEnd()
  $process.WaitForExit()
  $global:LASTEXITCODE = $process.ExitCode
  $output
}

$task = 'ovenlight'
$support = Join-Path $env:LOCALAPPDATA 'ovenlight'
$binDir = Join-Path $support 'bin'
$bin = Join-Path $binDir 'ovenlight.exe'
$config = Join-Path $support 'config.json'
$log = Join-Path $support 'ovenlight.log'
# The connector itself; other ovenlight processes, such as an MCP server, aren't it.
function Running {
  Get-CimInstance Win32_Process -Filter "Name = 'ovenlight.exe'" | Where-Object { $_.ExecutablePath -eq $bin -and $_.CommandLine -like '* run *' }
}

$me = [Security.Principal.WindowsIdentity]::GetCurrent()
if (-not ([Security.Principal.WindowsPrincipal]$me).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
  Fail 'install.ps1 needs an administrator PowerShell: right-click PowerShell, choose Run as administrator, and run it again.'
}
# A 32-bit PowerShell is given Program Files (x86), where the connector doesn't look for
# its uninstall script.
if ([Environment]::Is64BitOperatingSystem -and -not [Environment]::Is64BitProcess) {
  Fail 'install.ps1 needs the 64-bit PowerShell: open Windows PowerShell, not Windows PowerShell (x86), with Run as administrator, and run it again.'
}
# Only the computer's own accounts get the S4U task, which runs with nobody signed in:
# Windows refuses it for a work or school account (Microsoft Entra ID), and a domain may
# refuse it for its own.
$local = $me.Name.StartsWith("$env:COMPUTERNAME\", [StringComparison]::OrdinalIgnoreCase)
# One computer runs one connector: never take over another account's.
$existing = Get-ScheduledTask -TaskName $task -ErrorAction SilentlyContinue
if ($existing -and (New-Object Security.Principal.NTAccount $existing.Principal.UserId).Translate([Security.Principal.SecurityIdentifier]) -ne $me.User) {
  Fail "the connector here runs as $($existing.Principal.UserId): uninstall it from that account first"
}

# A release ships the binary next to this script; the source tree has go.mod instead.
$prebuilt = Join-Path $PSScriptRoot 'ovenlight.exe'
# go itself enforces go.mod's version, fetching a newer toolchain when it needs one.
if (-not (Test-Path $prebuilt) -and -not (Get-Command go -CommandType Application -ErrorAction SilentlyContinue)) {
  Fail 'install.ps1 needs Go to build the connector: winget install GoLang.Go, or https://go.dev/dl/'
}

# The binary this installs, judged where it is: the release's own, or one built next to
# this script.
if (Test-Path $prebuilt) {
  $new = $prebuilt
  Unblock-File $new # a downloaded release is marked as from the internet
} else {
  Write-Output "building $bin"
  $new = Join-Path $PSScriptRoot 'ovenlight.new.exe'
  $go = (Get-Command go -CommandType Application | Select-Object -First 1).Path
  # The release's tags, from connector/build-tags.
  $tags = Get-Content (Join-Path $PSScriptRoot 'build-tags')
  Push-Location $PSScriptRoot
  try { $null = Invoke-Program $go "build -trimpath -tags `"$tags`" -o `"$new`" ." } finally { Pop-Location }
  if ($LASTEXITCODE) { Fail 'go build failed' }
}

# A state folder this makes, with the folders the install always made, is made before the
# check, which then judges it as made: a new folder takes its parent's inheritable access
# list entries. One it finds is judged with nothing written into it.
if (-not (Test-Path -LiteralPath $support)) { New-Item -ItemType Directory -Force $binDir | Out-Null }
# The binary judges the state folder as its start will. Over a folder it refuses, it exits
# 1 with the refusal on stderr: the connector couldn't start there, so the one installed
# and its task stay as they were, and so does a folder it found.
# A binary Windows won't start couldn't run as the connector either, so that stops here
# too. Any other exit carries on to the check below that the connector started.
try {
  $null = Invoke-Program $new ('__state-folder "{0}"' -f $support)
} catch {
  # Windows' own reason, placed in the line, with no period of its own. On .NET 7 and later
  # a refused start's message puts the program and its folder first, so the reason is the
  # system's text for its error code alone. Some of those texts keep %1 for the program,
  # which becomes the binary's file name.
  $e = $_.Exception.GetBaseException()
  $reason = if ($e -is [ComponentModel.Win32Exception]) { (New-Object ComponentModel.Win32Exception ([int]$e.NativeErrorCode)).Message } else { $e.Message }
  $reason = $reason.Replace('%1', (Split-Path -Leaf $new)).TrimEnd() -replace '\.$', ''
  if ($new -ne $prebuilt) {
    Remove-Item -Force -ErrorAction SilentlyContinue $new
    Fail "install.ps1: Windows wouldn't start the connector built here ($reason), so nothing was installed and any connector already here runs as before. Windows can refuse a build that isn't signed, so to install anyway, use the install command, which installs a signed release"
  }
  Fail "install.ps1: Windows wouldn't start the connector ($reason), so nothing was installed and any connector already here runs as before. Try again, and if it keeps failing, write to team@snowyghost.com"
}
if ($LASTEXITCODE -eq 1) {
  if ($new -ne $prebuilt) { Remove-Item -Force -ErrorAction SilentlyContinue $new }
  Fail 'install.ps1: nothing was installed, so any connector already here runs as before. Fix the folder as the line above says, then run this install again.'
}

# %LOCALAPPDATA% is yours alone (and SYSTEM's and the Administrators'), and so is
# everything the connector keeps in it.
New-Item -ItemType Directory -Force $binDir | Out-Null
$staged = Join-Path $binDir 'ovenlight.new.exe'
if ($new -eq $prebuilt) {
  Write-Output "installing $bin"
  Copy-Item $prebuilt $staged -Force
} else {
  Move-Item $new $staged -Force
}

# The uninstall script is kept where only administrators can change it: a folder under
# Program Files made with its access list in place, as the site's install.ps1 makes its
# working folder. SYSTEM and the Administrators group may use it, Administrators own it,
# and it takes nothing from the folder it's in. Groups go by identifier, since their names
# change with Windows' language. The connector gives it each release's script as it
# updates (refreshUninstall in updater.go), and uninstall.ps1 --purge removes it.
$programFiles = [Environment]::GetFolderPath('ProgramFiles')
$kept = [IO.Path]::Combine($programFiles, 'Ovenlight Connector')
# The refusal names the folder and a name beside it in Program Files not yet taken, to
# rename it to: each candidate is tested by its own path alone, so nothing in the kept
# folder is opened or listed.
function FailKept {
  $asideName = 'Ovenlight Connector.old'
  for ($n = 2; Test-Path -LiteralPath ([IO.Path]::Combine($programFiles, $asideName)); $n++) { $asideName = "Ovenlight Connector.old$n" }
  Fail "couldn't make a folder for the uninstall script that only administrators can use, so nothing was installed and any connector already here runs as before. If ""$kept"" is already there, rename it with Rename-Item -LiteralPath ""$kept"" ""$asideName"" in this window and run this again. If it keeps failing, write to team@snowyghost.com"
}
if (-not [IO.Path]::IsPathRooted($programFiles)) { FailKept }
$locked = New-Object Security.AccessControl.DirectorySecurity
$locked.SetOwner((New-Object Security.Principal.SecurityIdentifier 'S-1-5-32-544'))
$locked.SetAccessRuleProtection($true, $false)
foreach ($sid in 'S-1-5-18', 'S-1-5-32-544') {
  $locked.AddAccessRule((New-Object Security.AccessControl.FileSystemAccessRule((New-Object Security.Principal.SecurityIdentifier $sid), 'FullControl', 'ContainerInherit, ObjectInherit', 'None', 'Allow')))
}
# Both calls hand back a folder that was already there, such as an earlier install's, so
# this checks that it is as asked. A folder that can't be made or read is refused too.
try {
  if ($PSVersionTable.PSEdition -eq 'Core') {
    [IO.FileSystemAclExtensions]::CreateDirectory($locked, $kept) | Out-Null
  } else {
    [IO.Directory]::CreateDirectory($kept, $locked) | Out-Null
  }
  $made = Get-Acl -LiteralPath $kept
} catch { FailKept }
$entries = $made.GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier]) | ForEach-Object { "$($_.IdentityReference) $($_.AccessControlType) $($_.FileSystemRights) $($_.InheritanceFlags) $($_.PropagationFlags)" }
if (-not $made.AreAccessRulesProtected -or $made.GetOwner([Security.Principal.SecurityIdentifier]).Value -ne 'S-1-5-32-544' -or
    ((@($entries) | Sort-Object) -join '; ') -ne 'S-1-5-18 Allow FullControl ContainerInherit, ObjectInherit None; S-1-5-32-544 Allow FullControl ContainerInherit, ObjectInherit None') {
  FailKept
}
Copy-Item -Force -LiteralPath (Join-Path $PSScriptRoot 'uninstall.ps1') -Destination (Join-Path $kept 'uninstall.ps1')

# If anything below fails, the old connector, still installed, starts again: moved back
# first if it was moved aside.
$aside = $null
try {
  # A running binary can't be replaced: stop the connector, disabled so a minute's try
  # doesn't start it again meanwhile (registering it again enables it).
  if ($existing) {
    Disable-ScheduledTask -TaskName $task | Out-Null
    Stop-ScheduledTask -TaskName $task
  }
  for ($i = 0; $i -lt 50 -and (Running); $i++) { Start-Sleep -Milliseconds 200 }
  # Windows won't replace or delete a running binary, such as an MCP server's, but renames
  # one: aside under a new name each time, and old ones go once nothing runs them.
  Get-ChildItem $binDir -Filter 'ovenlight.old*.exe' | Remove-Item -Force -ErrorAction SilentlyContinue
  # An update's trial and the binary it would roll back to go first, so the connector this
  # installs is never rolled back to it. update.json stays.
  $trial = Join-Path $support 'update-trial.json'
  if (Test-Path $trial) { Remove-Item -Force $trial }
  $prev = Join-Path $binDir 'ovenlight.prev.exe'
  Remove-Item -Force -ErrorAction SilentlyContinue $prev
  # One tick apart, so the names differ.
  $ticks = [DateTime]::Now.Ticks
  if (Test-Path $prev) { Move-Item $prev (Join-Path $binDir "ovenlight.old-$ticks.exe") }
  if (Test-Path $bin) {
    $aside = Join-Path $binDir "ovenlight.old-$($ticks + 1).exe"
    Move-Item $bin $aside
  }
  Move-Item $staged $bin -Force

  $run = 'run --service --log "{0}" --config "{1}" --state "{2}"' -f $log, $config, $support
  # At startup or sign-in, and every minute: Task Scheduler restarts a task only when it
  # fails to start, not when it stops, so each minute it tries, and a try while it runs
  # does nothing (IgnoreNew). The minutes count from long ago, not from now: were the clock
  # ahead now and set right later, the tries would stop until the time it shows now.
  $retry = New-ScheduledTaskTrigger -Once -At '2000-01-01' -RepetitionInterval (New-TimeSpan -Minutes 1)
  # With the account's administrator rights: an S4U task gets them whatever its run level
  # says, and the signed-in task asks for them, so both run alike. The connector starts
  # the apps with standard rights.
  if ($local) {
    $action = New-ScheduledTaskAction -Execute $bin -Argument $run
    $triggers = @((New-ScheduledTaskTrigger -AtStartup), $retry)
    $principal = New-ScheduledTaskPrincipal -UserId $me.Name -LogonType S4U -RunLevel Highest
  } else {
    # In the account's session, where a console program gets a window, so under a console
    # host with none. The connector stops with that host: stopping a task ends only the
    # process it started.
    $action = New-ScheduledTaskAction -Execute (Join-Path $env:SystemRoot 'System32\conhost.exe') -Argument "--headless `"$bin`" $run"
    $triggers = @((New-ScheduledTaskTrigger -AtLogOn -User $me.Name), $retry)
    $principal = New-ScheduledTaskPrincipal -UserId $me.Name -LogonType Interactive -RunLevel Highest
  }
  # Never stopped for running long or on battery, at normal priority (a task's default is
  # below normal).
  $settings = New-ScheduledTaskSettingsSet -ExecutionTimeLimit ([TimeSpan]::Zero) -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries `
    -MultipleInstances IgnoreNew -Priority 5
  Register-ScheduledTask -TaskName $task -Description 'Ovenlight connector (installed by install.ps1)' `
    -Action $action -Trigger $triggers -Principal $principal -Settings $settings -Force | Out-Null
  Start-ScheduledTask -TaskName $task
} catch {
  if ($aside -and -not (Test-Path $bin)) { Move-Item $aside $bin -ErrorAction Continue }
  if ($existing) {
    Enable-ScheduledTask -TaskName $task | Out-Null
    Start-ScheduledTask -TaskName $task
  }
  throw
}
# Windows can refuse to run it (Smart App Control refuses an unsigned one, such as a build
# from source), which the task itself never says.
for ($i = 0; $i -lt 50 -and -not (Running); $i++) { Start-Sleep -Milliseconds 200 }
if (-not (Running)) {
  Fail "the connector didn't start. Windows may have blocked it (Smart App Control refuses unsigned builds, such as one from source); otherwise the reason is at the end of $log"
}
Write-Output "installed the scheduled task $task (log: $log)"
if (-not $local) {
  Write-Output "it runs only while you're signed in, since yours is a work, school or domain account"
}

# Put ovenlight on your PATH. The registry keeps the PATH as written, %variables% and all;
# Windows' own setter would expand them for good.
$envKey = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $true)
$path = [string]$envKey.GetValue('Path', '', 'DoNotExpandEnvironmentNames')
$cmd = 'ovenlight'
if (($path -split ';') -notcontains $binDir) {
  $envKey.SetValue('Path', ((@($path.TrimEnd(';'), $binDir) | Where-Object { $_ }) -join ';'), 'ExpandString')
  # Tell Windows the environment changed (WM_SETTINGCHANGE), so a new PowerShell gets it.
  # .NET's setter sends that every time it sets or removes one of the account's variables,
  # even one that isn't there, as here, which leaves the PATH as written above. Add-Type
  # would compile the call, with some of the compiler's files in %TEMP%. PowerShell passes
  # $null to .NET as an empty string, which .NET Framework takes as a removal and newer .NET
  # writes as an empty variable. [NullString]::Value passes a real null, which removes it on both.
  [Environment]::SetEnvironmentVariable('OvenlightNoSuchVariable', [NullString]::Value, 'User')
  Write-Output "added $binDir to your PATH: open a new PowerShell to run ovenlight"
  $cmd = "& '$($bin -replace "'", "''")'" # a single quote doubled, for a folder such as O'Brien's
}
$envKey.Close()
# Only a release updates itself, not a pre-release or a build from source (semver in
# update.go), and not while updates-off, which a reinstall keeps, is there.
$version = try { (Invoke-Program $bin version).Trim() } catch { '' }
if ($version -match '^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$' -and -not (Test-Path (Join-Path $support 'updates-off'))) {
  Write-Output "the connector updates itself, at night, and sooner for a security fix. to turn that off: $cmd update off"
}
Write-Output 'next, try a welcome app on your phone (it adds one device to your Tailscale network):'
Write-Output "  $cmd welcome"
Write-Output 'or start your own app:'
Write-Output "  $cmd new `"My App`" --dir ~/src"
Write-Output 'or, if this computer already runs a web app, put it on your phone (with its port in place of 3000, and a name you don''t mind people seeing):'
Write-Output "  $cmd publish --port 3000 --name `"My App`""
Write-Output '  more on this: https://ovenlight.app/docs/apps-you-run'

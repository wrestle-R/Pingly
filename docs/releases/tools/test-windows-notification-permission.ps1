param([Parameter(Mandatory=$true)][string]$Binary, [Parameter(Mandatory=$true)][string]$AppId)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
$scope = [System.Windows.Automation.TreeScope]::Descendants
$all = [System.Windows.Automation.Condition]::TrueCondition
function Elements($Root) {
  $Root.FindAll($scope, $all) | Select-Object -First 4000
}
function Press($Root, [string]$Name) {
  foreach ($element in (Elements $Root)) {
    if ($element.Current.Name -eq $Name) {
      $pattern = $null
      if ($element.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]$pattern)) {
        $pattern.Invoke()
        return $true
      }
    }
  }
  return $false
}
# Hosted images disable app access globally. Enable it through the same
# Settings switch a person uses before requesting Pingly's own permission.
Start-Process 'ms-settings:privacy-notifications'
$deadline = [DateTime]::UtcNow.AddSeconds(30)
do {
  foreach ($settings in [System.Windows.Automation.AutomationElement]::RootElement.FindAll([System.Windows.Automation.TreeScope]::Children, $all)) {
    if ($settings.Current.Name -ne 'Settings') { continue }
    foreach ($element in (Elements $settings)) {
      if ($element.Current.Name -ne 'Let apps access your notifications') { continue }
      $toggle = $null
      if ($element.TryGetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern, [ref]$toggle)) {
        if ($toggle.Current.ToggleState -eq [System.Windows.Automation.ToggleState]::Off) { $toggle.Toggle() }
        $ready = $true
        break
      }
    }
    if ($ready) { $null = Press $settings 'Close Settings'; break }
  }
  if ($ready) { break }
  Start-Sleep -Milliseconds 500
} while ([DateTime]::UtcNow -lt $deadline)
if (!$ready) { throw 'Windows Settings did not expose its global notification access switch.' }
Start-Process explorer.exe -ArgumentList ('shell:AppsFolder\' + $AppId)
$deadline = [DateTime]::UtcNow.AddSeconds(30)
do {
  $app = Get-Process -Name pingora-desktop -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $Binary } | Select-Object -First 1
  if ($app) { break }
  Start-Sleep -Milliseconds 500
} while ([DateTime]::UtcNow -lt $deadline)
if (!$app) { throw 'The registered Windows application entry did not launch Pingly.' }
try {
  $condition = [System.Windows.Automation.PropertyCondition]::new([System.Windows.Automation.AutomationElement]::ProcessIdProperty, $app.Id)
  $deadline = [DateTime]::UtcNow.AddSeconds(40)
  do {
    $window = [System.Windows.Automation.AutomationElement]::RootElement.FindFirst($scope, $condition)
    if ($window -and (Press $window 'Settings')) { break }
    Start-Sleep -Milliseconds 500
  } while ([DateTime]::UtcNow -lt $deadline)
  if (!$window) { throw 'The installed Pingly window was not accessible.' }
  $deadline = [DateTime]::UtcNow.AddSeconds(20)
  do {
    if (Press $window 'Allow notification access') { $requested = $true; break }
    Start-Sleep -Milliseconds 500
  } while ([DateTime]::UtcNow -lt $deadline)
  if (!$requested) { throw 'Pingly Settings did not expose notification access.' }
  $deadline = [DateTime]::UtcNow.AddSeconds(60)
  do {
    $labels = @(Elements $window | ForEach-Object { $_.Current.Name })
    if ($labels -contains 'Notification permission granted.') {
      Write-Output 'The installed Pingly Settings flow obtained Windows notification listener permission.'
      exit 0
    }
    if ($labels -contains 'Windows did not grant notification access.') { break }
    foreach ($dialog in [System.Windows.Automation.AutomationElement]::RootElement.FindAll([System.Windows.Automation.TreeScope]::Children, $all)) {
      if ($dialog.Current.ProcessId -eq $app.Id) { continue }
      $text = @(Elements $dialog | ForEach-Object { $_.Current.Name }) -join ' '
      if ($text -match 'Pingly' -and $text -match 'notification') {
        if (!(Press $dialog 'Allow')) { $null = Press $dialog 'Yes' }
      }
    }
    Start-Sleep -Milliseconds 500
  } while ([DateTime]::UtcNow -lt $deadline)
  throw 'The installed Windows Settings flow did not confirm notification listener permission.'
} catch {
  if ($window) {
    @(Elements $window | ForEach-Object { $_.Current.Name }) | Set-Content "$env:RUNNER_TEMP/pingly-windows-permission.txt"
  }
  $diagnostics = @()
  $diagnostics += (Get-CimInstance Win32_OperatingSystem | Select-Object Caption, Version | Format-List | Out-String)
  foreach ($path in @(
    'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Policies\System',
    'HKLM:\SOFTWARE\Policies\Microsoft\Windows\AppPrivacy',
    'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\userNotificationListener',
    'HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\userNotificationListener',
    ('HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\userNotificationListener\' + $AppId.Split('!')[0])
  )) {
    if (Test-Path $path) { $diagnostics += (Get-ItemProperty $path | Format-List | Out-String) }
  }
  $diagnostics += (Get-Service -Name camsvc, WpnService -ErrorAction SilentlyContinue | Format-Table | Out-String)
  $diagnostics | Set-Content "$env:RUNNER_TEMP/pingly-windows-permission-os.txt"
  Start-Process 'ms-settings:privacy-notifications'
  Start-Sleep -Seconds 8
  foreach ($settings in [System.Windows.Automation.AutomationElement]::RootElement.FindAll([System.Windows.Automation.TreeScope]::Children, $all)) {
    if ($settings.Current.Name -eq 'Settings') {
      @(Elements $settings | ForEach-Object { $_.Current.Name }) | Set-Content "$env:RUNNER_TEMP/pingly-windows-permission-settings.txt"
    }
  }
  throw
} finally {
  & taskkill /PID $app.Id /T /F 2>$null | Out-Null
}

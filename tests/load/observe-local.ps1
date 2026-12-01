param([Parameter(Mandatory=$true)][string]$AdapterName)
$ErrorActionPreference = 'Stop'
$adapter = Get-NetAdapter -Name $AdapterName -ErrorAction Stop
if ($adapter.Status -ne 'Up') { throw 'NETWORK_ADAPTER_NOT_UP' }
$nic = Get-CimInstance Win32_PerfFormattedData_Tcpip_NetworkInterface | Where-Object { $_.Name -eq $adapter.InterfaceDescription.Replace('(','[').Replace(')',']').Replace('/','_') }
if (@($nic).Count -ne 1 -or $nic.CurrentBandwidth -le 0) { throw 'NETWORK_CAPACITY_NOT_OBSERVABLE' }
$cpu = Get-CimInstance Win32_PerfFormattedData_PerfOS_Processor | Where-Object { $_.Name -eq '_Total' }
$os = Get-CimInstance Win32_OperatingSystem
$processes = @(Get-Process -Name k6 -ErrorAction SilentlyContinue)
[pscustomobject]@{
 hostCpuPct = [double]$cpu.PercentProcessorTime
 hostMemoryPct = 100.0 * (1.0 - [double]$os.FreePhysicalMemory / [double]$os.TotalVisibleMemorySize)
 networkBytesPerSecond = [double]$nic.BytesTotalPersec
 networkCapacityBytesPerSecond = [double]$nic.CurrentBandwidth / 8.0
 k6WorkingSetBytes = [double](($processes | Measure-Object WorkingSet64 -Sum).Sum)
} | ConvertTo-Json -Compress

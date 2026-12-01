import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {join} from 'node:path';
const execute=promisify(execFile);

// TMPDIR riêng trở thành tiền tố user-data-dir của k6 Chromium; không xét Chrome theo tên.
export async function browserProcessesStopped(directory,{exec=execute,platform=process.platform}={}){
 if(platform!=='win32'||typeof directory!=='string'||!directory.includes('browser-runtime-'))return false;
 const marker=directory.replaceAll('\\','/').toLowerCase().replaceAll("'","''");
 const script=`$ErrorActionPreference='Stop'; $marker='${marker}/'; $processes=Get-CimInstance Win32_Process; @($processes | Where-Object { $_.ProcessId -ne $PID -and $_.CommandLine -and $_.CommandLine.Replace('\\','/').ToLowerInvariant().Contains($marker) }).Count`;
 try{
  const {stdout}=await exec(join(process.env.SystemRoot,'System32/WindowsPowerShell/v1.0/powershell.exe'),['-NoProfile','-NonInteractive','-Command',script],{windowsHide:true,timeout:10000});
  return stdout.trim()==='0';
 }catch{return false;}
}

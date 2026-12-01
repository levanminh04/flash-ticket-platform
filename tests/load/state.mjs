import { mkdir,lstat,open,rename,unlink,readFile,readdir,stat } from 'node:fs/promises';
import { dirname,resolve,join } from 'node:path';
import { randomUUID } from 'node:crypto';
import { execFileSync } from 'node:child_process';
const secured=new Set();
export async function assertNoLinks(path) {
  let p=resolve(path);
  for (;;) {
    try { if((await lstat(p)).isSymbolicLink()) throw Error('UNSAFE_LINK_PATH'); } catch(e) { if(e.code!=='ENOENT') throw e; }
    const parent=dirname(p); if(parent===p) break; p=parent;
  }
}
export async function privateDirectory(path) {
  path=resolve(path); await assertNoLinks(path);
  await mkdir(path,{recursive:true,mode:0o700});
  if(process.platform==='win32'&&!secured.has(path)) {
    const sid=execFileSync(join(process.env.SystemRoot,'System32','whoami.exe'),['/user','/fo','csv','/nh'],{encoding:'utf8',windowsHide:true}).match(/S-1-[0-9-]+/)?.[0];
    if(!sid) throw Error('PRIVATE_ACL_IDENTITY_FAILED');
    execFileSync(join(process.env.SystemRoot,'System32','icacls.exe'),[path,'/inheritance:r','/grant:r',`*${sid}:(OI)(CI)F`],{stdio:'pipe',windowsHide:true});
  }
  secured.add(path); return path;
}
export function redact(value) {
  if(Array.isArray(value)) return value.map(redact);
  if(value&&typeof value==='object') return Object.fromEntries(Object.entries(value).map(([k,v])=>[k,/password|secret|token|authorization|cookie|paymentUrl|cardNumber|cardholder|issueDate|otp/i.test(k)?'[REDACTED]':redact(v)]));
  return value;
}
export async function writePrivateJson(path,value) {
  await privateDirectory(dirname(path)); await assertNoLinks(path);
  const temp=`${path}.${randomUUID()}.tmp`, f=await open(temp,'wx',0o600);
  try {await f.writeFile(JSON.stringify(value,null,2)); await f.sync();} finally {await f.close();}
  await rename(temp,path);
}
export async function readJson(path,fallback) {
  await assertNoLinks(path);
  try {return JSON.parse(await readFile(path,'utf8'));} catch(e){if(e.code==='ENOENT'&&fallback!==undefined)return fallback;throw e;}
}
export async function appendJournal(path,record) {
  await privateDirectory(dirname(path)); await assertNoLinks(path);
  const f=await open(path,'a',0o600);
  try {await f.writeFile(JSON.stringify(redact(record))+'\n');await f.sync();}finally{await f.close();}
}
export async function privateBytes(path){
  await assertNoLinks(path);
  let total=0;
  let entries;try{entries=await readdir(path,{withFileTypes:true});}catch(error){if(error.code==='ENOENT')return 0;throw error;}
  for(const entry of entries){
    const child=join(path,entry.name);
    if(entry.isSymbolicLink())throw Error('UNSAFE_OUTPUT_LINK');
    try{total+=entry.isDirectory()?await privateBytes(child):(await stat(child)).size;}catch(error){if(error.code!=='ENOENT')throw error;}
  }
  return total;
}
export async function withRunLock(path,operation) {
  await privateDirectory(dirname(path));await assertNoLinks(path);
  let f;try{f=await open(path,'wx',0o600);}catch(e){
    if(e.code!=='EEXIST')throw e;
    // Chỉ thu hồi khóa khi OS xác nhận PID đã chết; PID tái sử dụng thì giữ khóa.
    let reaper;try{reaper=await open(`${path}.reap`,'wx',0o600);}catch{throw Error('RUN_LOCKED');}
    try{
      const owner=Number(await readFile(path,'utf8'));
      if(!Number.isInteger(owner)||owner<=0)throw Error('RUN_LOCK_INVALID');
      try{process.kill(owner,0);throw Error('RUN_LOCKED');}catch(error){if(error.code!=='ESRCH')throw Error('RUN_LOCKED');}
      await unlink(path);f=await open(path,'wx',0o600);
    }finally{await reaper.close();await unlink(`${path}.reap`);}
  }
  try {await f.writeFile(String(process.pid));return await operation();}finally{await f.close();await unlink(path);}
}

import test from 'node:test';
import assert from 'node:assert/strict';
import * as processes from '../browser-process.mjs';
import {spawn} from 'node:child_process';
import {once} from 'node:events';

test('real process query rejects a live owned marker without touching unrelated processes',async()=>{
 const marker='D:/fixture/browser-runtime-00000000-0000-4000-8000-000000000002';
 const child=spawn(process.execPath,['-e','setInterval(()=>{},1000)',marker+'/profile'],{windowsHide:true,stdio:'ignore'});
 try{await once(child,'spawn');assert.equal(await processes.browserProcessesStopped(marker),false);}
 finally{const closed=once(child,'close');child.kill();await closed;}
 assert.equal(await processes.browserProcessesStopped(marker),true);
});

test('owned browser stop proof rejects live or unreadable process evidence',async()=>{
 const directory='D:/fixture/browser-runtime-00000000-0000-4000-8000-000000000001';
 assert.equal(await processes.browserProcessesStopped(directory,{platform:'win32',exec:async()=>({stdout:'1'})}),false);
 assert.equal(await processes.browserProcessesStopped(directory,{platform:'win32',exec:async()=>({stdout:'0'})}),true);
 assert.equal(await processes.browserProcessesStopped(directory,{platform:'win32',exec:async()=>{throw Error('denied');}}),false);
 assert.equal(await processes.browserProcessesStopped(directory,{platform:'win32',exec:async()=>({stdout:'garbage'})}),false);
 assert.equal(await processes.browserProcessesStopped(null),false);
});

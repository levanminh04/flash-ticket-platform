export async function requestApi(config,{origin,method='GET',path,token,body,timeoutSeconds},fetchImpl=fetch) {
 const base=origin==='app'?config.baseUrl:new URL(config.issuer).origin;
 if(typeof path!=='string'||!path.startsWith('/')||path.startsWith('//')||/[\\\r\n]/.test(path)||decodeURIComponent(path).split('/').includes('..'))throw Error('API_PATH_DENIED');
 const u=new URL(path,base);
 if(u.origin!==base||(origin==='app'&&!u.pathname.startsWith('/api/v1/'))||(origin!=='app'&&!/^\/(admin\/realms\/|realms\/)/.test(u.pathname)))throw Error('API_PATH_DENIED');
 let r;
 try {r=await fetchImpl(u.href,{method,redirect:'manual',signal:AbortSignal.timeout((timeoutSeconds??config.requestTimeoutSeconds??10)*1000),headers:{Accept:'application/json',...(token?{Authorization:`Bearer ${token}`}:{}) ,...(body!==undefined?{'Content-Type':'application/json'}:{})},...(body!==undefined?{body:JSON.stringify(body)}:{})});}
 catch{throw Error('API_TRANSPORT_AMBIGUOUS');}
 if(r.status>=300&&r.status<400)throw Error('API_REDIRECT_DENIED');
 const text=await r.text();let data=null;
 if(text){try{data=JSON.parse(text);}catch{throw Error(`API_INVALID_JSON_${r.status}`);}}
 return {status:r.status,headers:r.headers,body:data};
}
export function requireStatus(response,status) {
 if(response.status!==status)throw Error(`API_STATUS_${response.status}_EXPECTED_${status}`);
 return response.body;
}
export const wait=ms=>new Promise(resolve=>setTimeout(resolve,ms));

const SANDBOX_HOST='sandbox.vnpayment.vn';
const PAYMENT_URL=/^(https?):\/\/([^/?#]+)([^#]*)(#.*)?$/i;
const HOST_AND_PORT=/^([a-z0-9.-]+)(?::([0-9]+))?$/i;

export function completeSandboxCheckout({paymentUrl,config,request,jar}) {
  const match=typeof paymentUrl==='string'?PAYMENT_URL.exec(paymentUrl):null;
  const authority=match?.[2]??'';
  const host=HOST_AND_PORT.exec(authority);
  if(!match||match[1].toLowerCase()!=='https'||match[4]||authority.includes('@')||!host||host[2]||host[1].toLowerCase()!==SANDBOX_HOST)
    return {outcome:'blocked',status:0,redirectHost:null,code:'PAYMENT_HOST_NOT_ALLOWED'};
  if(config?.workload!=='full-flow'||config?.sandboxEnabled!==true||typeof request!=='function'||!jar)
    return {outcome:'blocked',status:0,redirectHost:SANDBOX_HOST,code:'SANDBOX_CHECKOUT_DISABLED'};
  // Tài liệu hiện có chưa xác nhận protocol HTTP tự động hoàn tất thẻ/OTP.
  // Không gửi request tới ngân hàng đến khi có protocol được phép kiểm chứng.
  return {outcome:'blocked',status:0,redirectHost:SANDBOX_HOST,code:'CHECKOUT_PROTOCOL_UNVERIFIED'};
}

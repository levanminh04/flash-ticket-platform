import test from 'node:test';
import assert from 'node:assert/strict';
import { completeSandboxCheckout } from '../shared/vnpay-sandbox.js';

const config={workload:'full-flow',sandboxEnabled:true};

test('sandbox checkout blocks live and unknown hosts before any request',()=>{
  for(const paymentUrl of [
    'https://payment.vnpay.vn/payment?token=signed-value',
    'https://bank.example.invalid/pay',
    'http://sandbox.vnpayment.vn/pay',
    'https://user:pass@sandbox.vnpayment.vn/pay',
    'https://sandbox.vnpayment.vn:8443/pay',
    'not a url',
  ]){
    let requests=0;
    const result=completeSandboxCheckout({paymentUrl,config,request:()=>{requests++;return {status:200};},jar:{}});
    assert.equal(result.outcome,'blocked');
    assert.equal(result.code,'PAYMENT_HOST_NOT_ALLOWED');
    assert.equal(requests,0);
  }
});

test('sandbox URL guard works in the k6 runtime without a WHATWG URL global',()=>{
  const previous=globalThis.URL;
  try {
    globalThis.URL=undefined;
    const result=completeSandboxCheckout({
      paymentUrl:'https://sandbox.vnpayment.vn/payment?token=signed-value',
      config,
      request:()=>({status:200}),
      jar:{},
    });
    assert.equal(result.code,'CHECKOUT_PROTOCOL_UNVERIFIED');
  } finally { globalThis.URL=previous; }
});
test('approved sandbox URL remains blocked until provider HTTP protocol is verified',()=>{
  let requests=0;
  const jar={cookies:[]};
  const result=completeSandboxCheckout({
    paymentUrl:'https://sandbox.vnpayment.vn/payment?token=signed-value',
    config,
    request:()=>{requests++;return {status:200};},
    jar,
  });
  assert.deepEqual(result,{outcome:'blocked',status:0,redirectHost:'sandbox.vnpayment.vn',code:'CHECKOUT_PROTOCOL_UNVERIFIED'});
  assert.equal(requests,0);
  assert.deepEqual(jar,{cookies:[]});
  assert.doesNotMatch(JSON.stringify(result),/signed-value|token|card|otp/i);
});

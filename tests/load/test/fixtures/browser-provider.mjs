export function providerPageHtml(){
 return `<!doctype html><html><head><meta charset="utf-8"><title>Local provider fixture</title></head><body>
  <form method="POST" action="/submit">
   <label>Card<input name="card" autocomplete="off"></label>
   <label>Holder<input name="holder" autocomplete="off"></label>
   <label>Issue date<input name="issue" autocomplete="off"></label>
   <button class="next" type="button">Continue</button>
   <label>OTP<input name="otp" autocomplete="off"></label>
   <button class="confirm" type="submit">Confirm</button>
  </form>
 </body></html>`;
}
export function providerSubmittedHtml(){
 return '<!doctype html><html><body><main data-provider-submitted="true">Local provider form received.</main></body></html>';
}

const UUID=/^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
export function classifyBooking(status, body, intent) {
  if (!status) return {kind:'ambiguous',code:'NETWORK_OR_TIMEOUT'};
  if(status===401||status===403) return {kind:'auth',code:'AUTH_FAILED'};
  if(status>=500) return {kind:'system',code:`HTTP_${status}`};
  if(status!==201) return {kind:'business',code:typeof body?.code==='string'&&/^[A-Z_]{1,80}$/.test(body.code)?body.code:`HTTP_${status}`};
  const items=body?.items;
  if (!UUID.test(body?.orderId??'') || body.eventId!==intent.eventId || body.state!=='PENDING_PAYMENT' || !Number.isFinite(Date.parse(body.expiresAt)) || !Array.isArray(items) || items.length!==1) return {kind:'contract',code:'INVALID_ORDER'};
  const item=items[0];
  if(item.ticketTypeId!==intent.ticketTypeId||item.quantity!==intent.quantity||!Array.isArray(item.seats)) return {kind:'contract',code:'WRONG_ITEM'};
  if(intent.mode==='QUANTITY') {
    if(item.sectorId!=null||item.seats.length!==0) return {kind:'contract',code:'QUANTITY_HAS_SEAT'};
  } else if(item.sectorId!==intent.sectorId||item.seats.length!==1||item.seats[0].seatId!==intent.seatId) {
    return {kind:'contract',code:'WRONG_SEAT'};
  }
  return {kind:'success',orderId:body.orderId};
}
export function validateFullFlowEvidence({intent,order,payment,tickets,expectedTicketCount}) {
  if(!order||!payment||!tickets)return {kind:'ambiguous',code:'FULL_FLOW_EVIDENCE_MISSING'};
  if(order.orderId!==intent.orderId||order.eventId!==intent.eventId||payment.orderId!==intent.orderId)
    return {kind:'contract',code:'FULL_FLOW_ORDER_MISMATCH'};
  if(order.state==='ISSUANCE_FAILED'||payment.latestAttempt?.attemptState==='FAILED'||tickets.issuanceState==='FAILED')
    return {kind:'failed',code:'FULL_FLOW_TERMINAL_FAILURE'};
  if(payment.acceptedChargeId==null||payment.latestAttempt?.attemptState!=='SUCCEEDED'||order.state!=='COMPLETED'||tickets.issuanceState!=='COMPLETED')
    return {kind:'ambiguous',code:'FULL_FLOW_NOT_COMPLETED'};
  if(!Array.isArray(payment.refunds)||payment.refunds.length>0)
    return {kind:'contract',code:'FULL_FLOW_REFUND_OBSERVED'};
  if(order.currency!=='VND'||payment.latestAttempt.currency!=='VND'
    ||(intent.amount!=null&&(order.total!==intent.amount||payment.latestAttempt.amount!==intent.amount))
    ||payment.latestAttempt.attemptId!==intent.attemptId)
    return {kind:'contract',code:'FULL_FLOW_PAYMENT_MISMATCH'};
  if(!Number.isInteger(expectedTicketCount)||expectedTicketCount<1||!Array.isArray(order.items)||order.items.length!==1||!Array.isArray(tickets.tickets)||tickets.tickets.length!==expectedTicketCount)
    return {kind:'contract',code:'FULL_FLOW_TICKET_COUNT_MISMATCH'};
  const [item]=order.items;
  const quantityPurchase=intent.mode==='QUANTITY';
  const matchingSeat=quantityPurchase
    ? item.sectorId==null&&Array.isArray(item.seats)&&item.seats.length===0
    : item.sectorId===intent.sectorId&&item.seats?.length===1&&item.seats[0].seatId===intent.seatId&&item.seats[0].seatLabel===intent.seatLabel;
  if(item.orderItemId==null||item.ticketTypeId!==intent.ticketTypeId||item.quantity!==expectedTicketCount||!matchingSeat)
    return {kind:'contract',code:quantityPurchase?'FULL_FLOW_QUANTITY_MISMATCH':'FULL_FLOW_SEAT_MISMATCH'};
  const ticketIds=new Set();
  for(const ticket of tickets.tickets){
    if(!UUID.test(ticket.ticketId??'')||ticketIds.has(ticket.ticketId)||ticket.eventId!==intent.eventId||ticket.orderItemId!==item.orderItemId
      ||(quantityPurchase ? ticket.seatLabel!=null : ticket.seatLabel!==intent.seatLabel)||ticket.state!=='VALID')
      return {kind:'contract',code:'FULL_FLOW_TICKET_MISMATCH'};
    ticketIds.add(ticket.ticketId);
  }
  return {kind:'success',orderId:intent.orderId,chargeId:payment.acceptedChargeId,ticketIds:[...ticketIds]};
}
function matchesIds(expected,actual) {
  if(!Array.isArray(expected)||!expected.length||!Array.isArray(actual)||expected.length!==actual.length)return false;
  const unique=new Set(actual);
  return unique.size===expected.length&&expected.every(id=>unique.has(id));
}

export function validateRead(endpoint,status,body,expected) {
  if(status===401||status===403) return {kind:'auth',code:'AUTH_FAILED'};
  if(status!==200) return {kind:'system',code:`HTTP_${status}`};
  const valid= endpoint==='organizers-batch' ? Array.isArray(body)&&matchesIds(expected,body.map(item=>item?.organizerSubject))
    : endpoint==='payment-status' ? !!expected?.orderId&&body?.success===true&&body.data?.orderId===expected.orderId&&UUID.test(body.data.acceptedChargeId??'')&&body.data.latestAttempt?.attemptState==='SUCCEEDED'
    : endpoint==='buyer-tickets' ? body?.issuanceState==='COMPLETED'&&Array.isArray(body.tickets)&&body.tickets.every(ticket=>ticket?.state==='VALID'&&UUID.test(ticket.ticketId??''))&&matchesIds(expected?.ticketIds,body.tickets.map(ticket=>ticket.ticketId))
    : endpoint==='list'  ? Array.isArray(body?.items) && ('nextCursor' in body)
    : endpoint==='detail' ? UUID.test(body?.eventId??'') && body.mode==='SEAT_MAP' && Array.isArray(body?.seatMap?.sectors)
    : endpoint==='availability' ? UUID.test(body?.eventId??'') && ['seats','sectors','ticketTypes'].every(k=>Array.isArray(body[k]))
    : endpoint==='home' ? typeof body?.totalLiveEvents==='number' && Array.isArray(body.featured) && Array.isArray(body.upcoming)
    : ['categories','venues'].includes(endpoint) && Array.isArray(body);
  return valid?{kind:'success'}:{kind:'contract',code:'INVALID_READ_BODY'};
}

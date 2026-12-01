import test from 'node:test';
import assert from 'node:assert/strict';
import { classifyBooking, validateRead, validateFullFlowEvidence } from '../shared/contracts.js';
const id = '00000000-0000-4000-8000-000000000001';
const intent = { eventId:id, sectorId:id, ticketTypeId:id, seatId:id };
const body = { orderId:id,eventId:id,state:'PENDING_PAYMENT',expiresAt:'2030-01-01T00:00:00Z',items:[{ticketTypeId:id,sectorId:id,quantity:1,seats:[{seatId:id}]}] };
test('full-flow completion requires correlated payment, completed order and one valid matching ticket',()=>{
  const intent={orderId:id,eventId:id,seatId:id,seatLabel:'R1-1',ticketTypeId:id,sectorId:id,attemptId:'00000000-0000-4000-8000-000000000002',amount:'1000'};
  const order={orderId:id,eventId:id,state:'COMPLETED',currency:'VND',total:'1000',items:[{orderItemId:'00000000-0000-4000-8000-000000000003',ticketTypeId:id,sectorId:id,quantity:1,seats:[{seatId:id,seatLabel:'R1-1'}]}]};
  const payment={orderId:id,acceptedChargeId:'00000000-0000-4000-8000-000000000004',latestAttempt:{attemptId:intent.attemptId,attemptState:'SUCCEEDED',amount:'1000',currency:'VND'},refunds:[]};
  const tickets={issuanceState:'COMPLETED',tickets:[{ticketId:'00000000-0000-4000-8000-000000000005',eventId:id,orderItemId:order.items[0].orderItemId,seatLabel:'R1-1',state:'VALID'}]};
  assert.equal(validateFullFlowEvidence({intent,order,payment,tickets,expectedTicketCount:1}).kind,'success');
  assert.equal(validateFullFlowEvidence({intent,order:{...order,state:'ISSUING'},payment,tickets,expectedTicketCount:1}).kind,'ambiguous');
  assert.equal(validateFullFlowEvidence({intent,order,payment:{...payment,acceptedChargeId:null},tickets,expectedTicketCount:1}).kind,'ambiguous');
  assert.equal(validateFullFlowEvidence({intent,order,payment:{...payment,orderId:'other'},tickets,expectedTicketCount:1}).kind,'contract');
  assert.equal(validateFullFlowEvidence({intent,order,payment:{...payment,latestAttempt:{...payment.latestAttempt,attemptId:'other'}},tickets,expectedTicketCount:1}).kind,'contract');
  assert.equal(validateFullFlowEvidence({intent,order,payment:{...payment,latestAttempt:{...payment.latestAttempt,amount:'999'}},tickets,expectedTicketCount:1}).kind,'contract');
  assert.equal(validateFullFlowEvidence({intent,order:{...order,items:[{...order.items[0],seats:[{seatId:id,seatLabel:'R1-2'}]}]},payment,tickets,expectedTicketCount:1}).kind,'contract');
  assert.equal(validateFullFlowEvidence({intent,order,payment,tickets:{...tickets,tickets:[{...tickets.tickets[0],state:'VOID'}]},expectedTicketCount:1}).kind,'contract');
  assert.equal(validateFullFlowEvidence({intent,order,payment,tickets:{...tickets,tickets:[]},expectedTicketCount:1}).kind,'contract');
  assert.equal(validateFullFlowEvidence({intent,order,payment,tickets:{...tickets,tickets:[tickets.tickets[0],tickets.tickets[0]]},expectedTicketCount:1}).kind,'contract');
  assert.equal(validateFullFlowEvidence({intent,order,payment:{...payment,refunds:[{refundId:id,state:'PENDING'}]},tickets,expectedTicketCount:1}).kind,'contract');
});
test('201 must contain the exact requested seat and pending order', () => {
  assert.equal(classifyBooking(201, body, intent).kind, 'success');
  assert.equal(classifyBooking(201, {...body, items:[]}, intent).kind, 'contract');
  assert.equal(classifyBooking(201, {...body, eventId:'other'}, intent).kind, 'contract');
  assert.equal(classifyBooking(201, {...body, state:'COMPLETED'}, intent).kind, 'contract');
});
test('business refusal and ambiguous network failure are not successful bookings', () => {
  assert.equal(classifyBooking(409,{code:'SEAT_UNAVAILABLE'},intent).kind,'business');
  assert.equal(classifyBooking(0,null,intent).kind,'ambiguous');
  assert.equal(classifyBooking(401,{},intent).kind,'auth');
  assert.equal(classifyBooking(503,{},intent).kind,'system');
});
test('read content validation rejects 200 with wrong contract', () => {
  assert.equal(validateRead('list',200,{items:[],nextCursor:null}).kind,'success');
  assert.equal(validateRead('list',200,{}).kind,'contract');
  assert.equal(validateRead('availability',200,{eventId:id,seats:[],sectors:[],ticketTypes:[]}).kind,'success');
  assert.equal(validateRead('detail',200,{}).kind,'contract');
});

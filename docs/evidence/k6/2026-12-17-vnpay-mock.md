# VNPay mock activation — 17 December 2026

Only VNPay checkout is switched for the upcoming load-test window. No load test is started by this configuration change. HPA remains one replica, test events remain hidden, and Ticket delivery configuration is unchanged.

Payment returns `http://127.0.0.1:18091/checkout`. The URL is opened by k6 on the load generator, not by Payment or a remote user's browser. The existing mock container listens only on that generator's loopback interface, uses signed IPNs and keeps its private environment outside Git.

The `payment-vnpay-load-test` Kubernetes Secret supplies dedicated test merchant/hash values through explicit Deployment references. The original `payment-service-secret` sandbox credentials and protected CD environment remain unchanged. Provision the dedicated Secret and the matching private mock environment before applying these manifests to a fresh cluster; never commit either key.

To restore the interactive demo, stop the mock after all pending callbacks have drained, restore `VNPAY_PAYMENT_URL=https://sandbox.vnpayment.vn/paymentv2/vpcpay.html`, and point both `VNPAY_TMN_CODE` and `VNPAY_HASH_SECRET` references back to `payment-service-secret`. Roll out Payment and verify its signed sandbox checkout URL. Refund simulation is outside this mock's scope.

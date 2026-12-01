# Main-2 four workers — admitted / verified

**Trạng thái cuối:** 2026-11-29T23:52:18Z, ft197/ft254/ft205/ft183 cùng4worker friend đã Ready/schedulable/applicationpool, không còn validation taint trong config/API, diagnostic sạch. Admission và post-check đều exit0. Xem [bàn giao tám worker](2026-11-30-worker-auth-and-image-gates.md). Nội dung sau đây là các checkpoint lịch sử, không phải blocker hiện tại.

Ngày2026-11-29. Account517820486461/nativeaws-mcp-main-2/Sydney. Userduyệtspec/plan/installer; sauCreateVpcdenial user “Cho phép tạo VPC main-2”.

## Đã chạy

STS.GetCallerIdentityguard517 trướcmutation. DescribeVpcs confirmsoneexistingdefault172.31/16, noforeignpartialrun. CreateVpc(CidrBlock10.100.0.0/16,InstanceTenancydefault,tasktagmain2-four-workers-20261129,Nameft-main2-four-workers-20261129) success16:22:16UTC:
- VPC `vpc-093b2884b808d4a8a`.
- DescribeVpcs owner/CIDR/tag/stateavailablePASS.
- ModifyVpcAttribute EnableDnsSupporttrue; EnableDnsHostnamestrue; DescribeVpcAttribute bothtrue16:22:53UTC.

STS/DescribeSubnets VPCnewemptyguard; CreateSubnet(VpcIdabove,CidrBlock10.100.1.0/24,AvailabilityZoneIdapse2-az1,tasktag/Nameft-main2-four-workers-public) success16:23:22UTC:
- subnet `subnet-0613bac4f7a2b5940`, available/ap-southeast-2a/apse2-az1, MapPublicIpOnLaunchfalse. EC2laterexplicitautoIPv4.
- IDs savedimmediatelylocalworkspacevpc-created.json/subnet-created.json. NoEC2main2yet.

## Checkpoint cũ — IGW denial (đã giải quyết ở phần tiếp theo)

CallintendedSTS→DescribeInternetGateways→CreateInternetGateway(Nameft-main2-four-workers-igw/tasktag) deniedbyclassifierBEFOREexecution. **BLOCKED_CREATE_IGW_APPROVAL** requiresuserexplicitmain-2IGWapproval. NoAPIinthatcallran; noIGWcreated/attached. Noalternateprofile/tool/permissionworkaround.

ChưacustomRT/workerSG/3peerings/routes/keyimport/EC2main2. Existing4friendworkersReadyisolated, allmandatoryPodnetwork/auth/image/admissiongatesnotdone. Noapp/controlplane/datastorechangeinthischeckpoint. NoGitcommit/push.

## Checkpoint mới nhất — BLOCKED_MAIN_MCP_CONNECTION

User cho phép toàn bộ setup theo approvedplan, không hỏi từng bước. Đã thực thi STSguard/Describe trước mutation, nativeMCP từngaccount:

- CreateInternetGateway `igw-0029f40c9ba9fab99`16:25:38UTC; AttachInternetGateway VPCnew/Describeattachmentavailable16:26:02UTC.
- CreateRouteTable `rtb-0e67b20f4a6646206`16:26:20; AssociateRouteTable `rtbassoc-01f502793cfba669f`subnetnew; CreateRoute0/0→IGWnew; Describereadbackassociated/active16:26:46UTC.
- CreateSecurityGroup `sg-081866dc2610a46c2`16:27:06; AuthorizeSecurityGroupIngress23rules16:27:30: SSHadmin/32+udp8472/tcp10250×11exactnodeIPs/32. No publicoverlay/kubelet. Exactreadbackpending.
- CreateVpcPeeringConnection sequential3: main `pcx-01dbe269d80035a43`16:27:48; workers `pcx-0b3b63f5043af1b95`16:28:15; friend `pcx-0d1c5ad597acd0641`16:28:51UTC. Workers/friendSTS/Describe/Accept/Describebothactive; mainnotaccepted.
- CreateRoute4success: newRT10.80/16→workerspeering,10.90/16→friendpeering; oldworkersRTrtb-04d4162db6ee80bc7/friendRTrtb-0e6cf3f14b2cb8bc1return10.100.1/24. Readbackpending.
- AuthorizeSGoldworkers+12ft176/+8ft0/friend+8, allsource10.100.1.11–14/32/privateportsapproved. RuleIDsworkspace sg-rule-ids.json; no revoke/publicaddition; exactreadbackpending.
- ImportKeyPairreepubliconly→`key-0dd445cf9be0e92c4`; DescribeKeyPairsIncludePublicKeyexactpublickeymatchPASS. ImportedfingerprintdiffersEC2-createdfingerprintformat; compareactualpublickeynotformat. NoprivatePEMread/copy/rotation.

### Lỗi công cụ main / không chạy

Native aws-mcp-main aws___run_script returnedUnknown tool3calls; WaitForMcpServersreadydidnotresolve. NoAPIaudit/noacceptfromthosecalls. Notpermissiondenial. SameprofileofficialMCPadapterattempt via auditedrequest:

```bash
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-k3s-four-workers-budget/aws-profile-mcp.py aws-mcp-main D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/main-peering-request.json D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/main-peering-result.json
```

Backgroundbq8jragn8 exit1 atMCPinitialize: protocol/authenticationerrorbeforetools/call, noAWSAPI. Khôngđổiaccount/permission hoặcblindmutationretry. Cầnkhôiphụckếtnốiaws-mcp-main/account549 đểacceptmainpeering/returnroute/supplementalSGft84. Chưacác3thao tácnày, networknotready, **chưaRunInstancesmain-2**. Đãlàmphầnđộclậpkhác; khôngxinphêduyệtlạiscope. Existing4agentsReadyisolated/chưaadmission, remainingPod/auth/imagegatesnotdone. Snapshotworkspace network-partial-1629.json.

## 16:42–16:51UTC — connection restored /4EC2created /joinrunning

mainloginprofile549confirmed. SameprofileMCPadapter bwt2iz71m exit0: STS/Acceptpcx-01dbe269d80035a43/Describereadbackactive; nativeMCPthenrestored. Mainreturn10.100.1/24routecreated; CreateSGsg-0803d178c7a467c0e16:42:55, Authorize32exactnew/32rules, ListServiceQuotasSGperENI5, ModifyENIft84attach3SGpreservingold2; DescribeENIandSGexactPASS. main2outbound172.31/16created. AllaccountsDescribeRT/SGreadback6routes+SGsetsPASS,3peeringsactive; newNACLallowall,subnetnoENI. Budget16:45:28UTC140USD/forecast138.15/headroom1.85,exceptionapproved.

SequentialRunInstances01–04 success16:46:06/16:46:32/16:46:58/16:47:25UTC; beforeeachDescribeexactpartialIDs/STS. Instancesandvolumes:

|Node|Instance|Private|Public|Rootvolume|
|---|---|---|---|---|
|ft197|i-02f709ffe263df793|10.100.1.11|13.54.190.197|vol-0c3760d77687c2d74|
|ft254|i-01d8d317f976b738f|10.100.1.12|3.25.59.254|vol-09c789734c94ee92b|
|ft205|i-01abdca74a3bb8ce1|10.100.1.13|3.107.99.205|vol-06a4efca9a1a7d409|
|ft183|i-012c7454dcdfad534|10.100.1.14|15.134.136.183|vol-095edbfe05dee7026|

Eachm7i-flex.large/ree/AMIapproved/one20GiBgp3encryptedAWSmanagedkey/default3000IOPS125throughput/deleteflag/noIAM/detailedmonitoring/extra/IMDSrequiredhop1/autoIPv4. DescribeInstancesVolumesKMSconfigurationPASS16:47:59. InitialAWSstatusinitializing; finalall4running/systeminstanceEBSok16:50:52UTC.

GetConsoleOutputfilteredED25519fingerprintsinmemorynorawconsole; localexecuted:

```bash
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/prepare-host-helpers.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/pin-new-hosts.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/host-preflight.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/prepare-join.py
```

Pin/hostchecksall4exit0; privateTCP7targetsPASS, noK3sstate. preparejoinexit1baselinecomparison; diagnosticonlyrerunexit2showsfrontendimagechanged,1/1Ready/HPAunchanged; currentdigestreboundprejoin-bindings.jsonwith7currentNodeUIDs. Noappchangebythistask. Sourcehelpersseparateworkspacepaths/newIPstaskrun, reviewedstateawarenoreinstall.

Startedbackground bntk5p6rd (notcompletedyet):

```bash
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-29-main-2-four-workers/join-workers.py
```

**JOIN_RUNNING_NOT_VERIFIED**. Noassertion8nodesReady/admissionyet; original4remainisolated. FullPodnetwork/auth/currentimage/diskgatesstillpending. Currentbindingsworkspacecheckpoint-1651.json/instances.json/trust/host-preflight.

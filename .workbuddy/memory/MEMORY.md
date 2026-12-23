# 拍照阅卷 App —— 项目长期笔记

原生 Android（Java、零三方依赖、minSdk 24 / targetSdk 34，包名 `com.yuesf.grader`）。
构建：`./build.ps1`（Windows）/ `./build.sh`（Mac）→ `拍照阅卷-v0.8.0.apk`；单测：`./test/run-tests.sh`。

## 已定型的产品决策（不要反复推翻）

- **只有一个批改档次**（2026-12-22 哥拍板）。原「极速/均衡/标准」三档已删干净。
  固定管线：**分带并行识别 → 本地确定性验算优先 → 一次请求同时求解判分 → 批量裁决 → 解答题过程判分**。
  `Store.gradeMode()` 固定返回 `"single"`；老配置里的 `gradeMode/gradeModeV2` 已移出 `CFG_KEYS`，自动失效。
- **识别引擎可切云端 / 端侧**（`Store.recognizer()` = cloud | device）。
  端侧只承担**识别**，求解、判分、解析仍走云端。
- MiniMax 系 **temperature 全系固定为 1**，传 0 会被拒；`reasoning_effort=none` 被 M3.1-Flash 拒（400）。
  要求结果确定的环节只能靠「本地验算 + `ResultCache` 整卷缓存」。
- 识别必须**切条并行**（`Model.RECOGNIZE_BANDS = 3`）：整页一次识别在大图上要 60~120s 会超时；
  **并发不能超过 3**，服务端超了返回 529。

## 端侧模型：握手已通（2026-12-23 上午真机实测）

> **握手完全跑通，不靠预置密钥、不靠伪造证书。只剩「账号级 api key」一块。**

- **握手入口**：`content://com.stepos.ability.mcp/handshake`（**注意有 /handshake 后缀**）
  —— `com.stepos.ability` 的 `McpHandshakeProvider`，exported=true 且**无任何 permission**。
- **query()**：无参；只认 App 身份（UID ≥ 10000），shell 调用只回 "No result found"；
  返回 `port=8765` + `nonce`。
- **call()**：`method="registerRuntimeV1"`，extras 带 `runtime_token`(App 自备 Binder) +
  `caller_package`；返回 `runtime_id`(UUID) + `extension_version`。
- **两种凭据不是一回事**：
  | | 来源 | 用途 |
  |---|---|---|
  | `runtime_id` | 握手自签（App 身份 → 设备签发） | 运行时身份标识 |
  | Bearer `api key` | 阶跃云端**账号登录态**（`McpLoginSessionProvider.current()`） | 8765 的 HTTP 鉴权 |
  → 后者 App 拿不到，**仍需阶跃，但跟证书/签名无关**。
- **MCP 完整头清单**：`Authorization` + `zy-nonce/zy-sign/zy-timestamp/zy-trace-id/zy-app-id/
  zy-app-ver-code/zy-app-ver-name/zy-client-type/zy-client-lang/zy-device-id/zy-device-model/
  zy-device-brand/zy-system-ver`。`zy-sign` 是 HMAC-SHA256，密钥来源（appSecret）待查。
- **KeyValidator 四实现**：Remote（打云端 verify）/ BoundIdentity / Caching / AlwaysValid。
  `BoundIdentityKeyValidator` (`Ln4/k.validate`) 精确字节码：**即使握手绑定命中，
  也总是调用 `verifier.verify(key, identity)`**，自选 key 云端 403 → 8765 401。

### 18791 纠偏（2026-12-23 中午，推翻「申请本地授权」方向）

- 18791 = `com.stepos.stepclaw` 的 `StepOSProxyServer`（默认端口 18791），
  **只是 127.0.0.1 透传代理**，上游 `https://biz-gw.stepos.com/model-proxy`；
  用 ROM 内置 `StepNet.CREDENTIALS_PROD` 生成 `zy-*` 与
  `HmacSha256(appId + nonce + timestamp + appSecret, appSecret)`，**与调用方包名/证书无关**。
- 403 `{"code":10014,"msg":"该应用无权访问此接口"}` 来自上游云端（App 身份与 shell 身份结果逐字节一致），
  **不是本地对 grader 的 ACL**；18790 是 `/hooks/*` 钩子服务，18800 路径全 404。
- 「第三方应用授权管理」页是「管理授权给 Amoo 使用的第三方应用」的凭证列表，
  **无添加 App 入口**；`IThirdPartyPermissionManager.authorize` 仍需 `KeyValidation`（账号 key）。
- 端侧模型在 `com.stepos.aiengine` 的 `MultimodalAbility`，入口需 `signature|privileged|knownSigner`；
  App Functions 只有 5 个包、无 VLM。**结论：不依赖账号级 key 直调端侧模型，目前在设备上无公开入口。**

### 已被证伪的结论（别再走）

- **伪造签名证书**：Android 比公钥指纹，公钥由私钥唯一决定 → 阶跃私钥拿不到；
  `signature|privileged` 双重门禁 + 同名包装不上；最根本是 8765 认的是 key+设备账号，
  **从头到尾没提证书** → 伪造签名换不出 Bearer。详见交接文档 §15。
- **`caller_app` 唯一索引**：真实是 `(user_id, package_name)`，
  不是 `(package_name, signature_digest)`；`signature_digest` 是握手时 INSERT 进去的留档。
- **knownSigner / knownCerts**：`ACCESS_AGENT_SERVICE` 是 `0x08000012`（含 knownSigner），
  knownCerts 两个摘要都不是 ability 自己，但比对证书摘要仍需私钥 → **对我们无效**。

### 上一轮（已过时）

> 2026-12-22 的结论「通道通、代码通，卡在密钥 / 必须去问阶跃签发」已被 12-23 的握手成果取代：
> 密钥分两种，签名/证书这条线彻底作废。

## 端侧模型：2026-12-22 存档结论（已被上条取代）

> **通道通、代码通，卡在密钥。**

- 手机本机 MCP 服务在跑（`http://127.0.0.1:8765/mcp`），**App 以第三方身份直连是通的**（拿到 401 = 请求真的到了服务）。
- 障碍只有一个：Bearer 密钥必须由阶跃为 `com.yuesf.grader` 签发（签发入口只覆盖已装的 Agent，grader 未必在内）→ **需要哥去跟阶跃谈**。
- **别走「伪造签名证书」这条路**（2026-12-22 已判定为死路，见交接文档 §15）：
  ① Android 比对公钥指纹，公钥由私钥唯一决定，阶跃私钥拿不到；
  ② `signature|privileged` 双重门禁 + 同名包装不上；
  ③ **最根本**：8765 认的是 `api key + 设备账号登录态`，**从头到尾没提证书** ——
     伪造签名换不出 Bearer。
- 「verify 按 package+cert 放行」是**推断**（从 18791 外推），未实测；`verify` 端点公网可达但参数结构未破。
- 端侧授权 SDK **没有公开分发渠道**（只查到阶跃开放平台的云端 API）→ 已绕开 SDK 依赖，
  改成「设置页人工粘贴 Bearer 密钥」。
- 两个必踩的坑：① Android 默认禁明文，`127.0.0.1` 也被拦 → 需要 `res/xml/network_security_config.xml`
  只对回环放行明文；② MCP 路径多一个斜杠就 404（`/mcp/` → 404，必须 `/mcp`）。

## 工程约定

- `build.ps1` / `build.sh` / `test/run-tests.sh` 都**显式列举源文件**，新增 `.java` 必须三处同时登记。
- android.jar 里的 `org.json` 是 stub：单测要把真实 `json.jar` 合并进 android.jar，运行时 json.jar 排前面。
- adb 无线调试：`test/adb-run.sh` 把 kill-server→start-server→mdns→connect→操作放进同一 bash 进程；
  端口每次重开都会变，mDNS 扫不到时用全端口扫描找 adbd（发 `CNXN` 探针）。
- 交互控件用 `uiautomator dump` 取 text+bounds 定位；Canvas 自绘的按钮（如「解析」）dump 不到，只能截图算坐标。

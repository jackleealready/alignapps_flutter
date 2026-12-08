# Changelog

## 0.5.4 - 2026-12-08

- iOS: 修复 IDFA 获取。iOS 14+ 不再用已废弃的 `ASIdentifierManager.isAdvertisingTrackingEnabled` 作为二次判断，ATT 授权后能正确读到 IDFA。
- iOS: ATT 晚授权自动补采。SDK 在启动和回前台时检测 ATT/IDFA；若 ATT 在 init 之后（例如由 `app_tracking_transparency` 触发）才授权，会自动回填本地 install 事件并调用 `install-attributions/refresh` 同步服务端，带去重避免重复请求。
- 文档: iOS 初始化流程改为始终初始化 FBSDK，并在 `initializeSdk()` 之前按 ATT 状态设置 `setAdvertiserIdCollectionEnabled`；仅在 ATT 授权时读取/回传 `anon_id`。
- Demo: 接入 `app_tracking_transparency` + `facebook_app_events`，按“ATT → FBSDK → AlignApps”顺序初始化。
- 文档/构建: 补充 Android 原生接入文档与 AAR 更新。

## 0.5.3 - 2026-11-29

- iOS: 修复启动死锁。`start()` 持有非递归 `NSLock` 时调用 `flush()` / `startSessionIfNeeded()`，导致二次启动（session 过期）或 `enableOdm=false` 首次启动时同线程重入锁卡死（8badf0d）。改为初始化完成后释放锁再执行 flush。
- Android: 原生 SDK 升级到 0.2.2，事件 device JSON 上报 `country_code`（Locale 国家），用于 Google App Conversion 的 `ctry_c`。
- iOS: 已上报 `country_code`，本次无改动。

## 0.5.2 - 2026-11-27

- iOS: 修复每次启动重复创建 install 事件的问题；install 事件只创建一次，避免重复上报 install。

## 0.5.1 - 2026-11-27

- iOS: 隐私清单改为构建期自动注入。宿主在 `ios/Flutter/AlignappsPrivacyDomain.txt`（或 `ALIGNAPPS_TRACKING_DOMAIN`）提供独立归因域名，插件的 `ios/inject_privacy_domain.sh` 会把域名写入 `alignapps_flutter_privacy.bundle/PrivacyInfo.xcprivacy`。
- iOS: 上报地址路由。ATT 已授权且 `advertisingId=true` 时，SDK 从隐私清单读取 consent 域并上报；其他情况走 `serverUrl`（analytics）；未授权时会清理队列中的 IDFA。
- iOS: 对齐 Adjust。ATT 拒绝后不再采集/写入/回传 Meta `anon_id`；ATT 授权用户保留 anon_id；Google ODM 保持不变。
- Android: `getDeviceInfo` 校验 LAT、consent、空值和零 UUID；不满足时返回 null，避免 Google Play 广告 ID 政策风险。
- iOS: 隐私注入脚本找不到已构建 bundle 时直接构建失败，避免首包打入 fallback 清单。
- iOS: `requestTrackingAuthorization` 前检查 `NSUserTrackingUsageDescription`，缺失时记录日志、返回 denied，避免系统异常。
- iOS: 缺少归因域名时构建直接失败，避免打出 tracking=true 但没有 domains 的不合规包。
- iOS: 宿主准备 2 个独立域名：`analytics.` 用作 `serverUrl`（实际上报），`consent.` 写入 `AlignappsPrivacyDomain.txt`（隐私清单的 tracking 域）；都不能用于业务。
- 文档：重写「iOS 隐私清单」为两个域名的接入方式；`PrivacyInfo.host-app.xcprivacy.template` 改为仅用于宿主自身追踪。
- 文档：初始化步骤要求宿主在引导/ATT 返回后再初始化 SDK，避免 install 先以无 IDFA 上报。

## 0.4.0 - 2026-11-27

- iOS: 隐私清单（`PrivacyInfo.xcprivacy`）不再内置固定追踪域名，宿主 App 需按模板声明自己的 `NSPrivacyTrackingDomains`（见 README「iOS 隐私清单」）。
- iOS: 新增 `ios/PrivacyInfo.host-app.xcprivacy.template` 供宿主 App 使用。
- 文档：更新 iOS 隐私清单接入步骤；初始化示例支持可选的 `--dart-define=ALIGNAPPS_SERVER_URL` / `ALIGNAPPS_APP_KEY` 注入。

## 0.3.2 - 2026-11-23

- Flutter: 新增 `AlignappsConfig.metaAnonId` 与 `AlignappsFlutter.setMetaAnonId()`，用于把 Meta App Events SDK 的 `anon_id` 随事件上送（ATT 拒绝下的 Meta 匹配信号）。
- iOS: 事件会携带 `meta_anon_id`，并通过 install refresh 接口更新服务端已有的安装归因。
- iOS: click parameters are recorded as `CLICK_MATCH` instead of `SAN`.
- iOS: non-install events wait for install attribution (`PENDING_ATTRIBUTION`) and are backfilled.
- iOS: Google App Conversion adds `gclid_only_request`, real consent (`ad_user_data`/`ad_personalization`/`eea`), OS build in User-Agent, and channel-based cross-network decision.
- iOS: ODM waits before first flush; ATT authorization refreshes server-side IDFA.
- iOS: Privacy Manifest declares advertising data, product interaction, purchase history and other usage data.
- Flutter: `AlignappsConsent` supports optional `adUserData`, `adPersonalization` and `eea`.

## 0.3.1 - 2026-11-20

- Bundle the Android SDK classes in `android/libs/alignapps-sdk.jar` so the plugin can be consumed as a Git dependency without any Maven repository.
- Merge the SDK required permissions into the plugin manifest and embed its consumer ProGuard rules.

## 0.3.0 - 2026-11-17

- Added iOS native implementation of the AlignApps attribution core.
- Added IDFA/IDFV/ATT device context for iOS.
- Added SKAdNetwork conversion value APIs and SKAN 4 callback.
- Added Google On-device Conversion Measurement (`odm_info`) collection.
- Added `requestTrackingAuthorization`, `getAttStatus`, `updateSkanConversionValue` and `disableSkanAttribution` Dart APIs.

## 0.2.0 - 2026-11-09

- Default `AlignappsConsent` now enables `analytics` and `advertisingId`.
- Updated native SDK dependency to `com.alignapps:alignapps-sdk:0.2.0`.

## 0.1.0 - 2026-11-06

- Initial Flutter bridge for the AlignApps Android SDK.

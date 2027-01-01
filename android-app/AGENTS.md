# Android 模块约定

本文件补充根目录 `AGENTS.md` 中适用于 `android-app` 的专项约定。

## 应用配置存储

- Android 端的非敏感本地应用配置（例如外观主题模式、服务地址等）统一使用 Jetpack DataStore（Preferences DataStore，集中通过 `AppPreferences.kt` 中的 `AppPreferencesStore` 读写），禁止新增或回退使用 `SharedPreferences`。
- 同一配置文件在同一进程内只保留单一应用级 `DataStore` 实例（使用 `Context.preferencesDataStore` 托管），避免多实例冲突；单元测试通过 `PreferenceDataStoreFactory` 注入隔离临时文件。
- 配置读取需配备文件损坏恢复（`ReplaceFileCorruptionHandler`）并在流边界处理 `IOException`，不得吞掉协程取消异常；配置写入通过挂起函数在协程中完成，不在主线程同步阻塞落盘。
- 设备登录凭据等敏感数据继续使用独立加密存储（`EncryptedDeviceSessionStore`），不放入普通配置 DataStore。

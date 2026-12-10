# LSPosed 模块开发笔记（从 CallSmsManager 里踩出来的）

这份文档不是 LSPosed 入门教程，而是**做「普通 App + 注入系统进程执行特权操作」这类模块时的工程经验**。
目标场景：App 自身权限不够（受限权限、系统签名校验），需要在某个系统进程里借它的 uid 干活。

本项目用到的就是这一种：短信 / 通话记录写不进去，于是把代码注入 telephony / contacts provider 进程，
在那里调 `ContentResolver`（uid 相同，AMS 直接放行）。下面每条结论都有对应的踩坑记录，直接抄结论能省几天。

> 版本对应 1.1.14。所有结论在 HyperOS / Android 14 上验证过，AOSP 行为一致。

---

## 0. 一句话结论

| 想干的事 | 该走的路 |
|---|---|
| 读写受限权限保护的 provider（短信、通话记录、通讯录等） | LSPosed 注入 provider 进程，在进程内用 `ContentResolver` |
| 只是写几行数据、机器已 root | `su -c content` 也能干，但文本解析坑多（见第 8 节） |
| 完全没 root、也没装 LSPosed | 老实做默认短信/拨号应用，或放弃写操作 |

注入点是**业务进程**（provider 所在进程），不是 `system_server`、不是 `SystemUI`。
那两处一旦 Hook 出错就是整机问题，收益却往往不值。

---

## 1. 工程骨架：一个 APK，两副面孔

同一个 APK 既是普通 App，又是 Xposed 模块。关键是 `META-INF/xposed/` 三个文件，缺一个 LSPosed 都不认：

```
app/src/main/resources/META-INF/xposed/
├── module.prop        # 元数据（最小 API、scope 是否静态、异常模式…）
├── scope.list         # 默认作用域，一行一个包名
└── java_init.list     # 模块入口类，一行一个（实现 XposedModule 的子类）
```

`module.prop` 实操取值：

```properties
minApiVersion=101
targetApiVersion=101
staticScope=true
exceptionMode=protective
autoHotReload=false
```

- `staticScope=true`：scope 固定写在 `scope.list` 里，运行期不动态改。省事、可预测。
- `exceptionMode=protective`：Hook 回调里抛异常不会把宿主进程带崩，代价是**你必须自己看日志**，
  否则异常被吞掉，表现成「Hook 明明注册了但什么都没发生」。
- `autoHotReload=false`：**模块代码更新后必须重启目标进程**。这一条在交付给用户时一定要写进说明，
  否则用户「覆盖安装 apk」后跑的还是旧代码（本项目 1.1.13 就吃过这个亏，见第 9 节）。

`build.gradle.kts` 三处必须注意：

```kotlin
// 1) libxposed api 只能 compileOnly，运行时由框架提供，打进 APK 会重复类
compileOnly(files("libs/libxposed-api-102.jar"))   // 或 compileOnly("io.github.libxposed:api:102.0.0")

// 2) META-INF/xposed/* 必须完整保留，AGP 默认会剔掉部分 META-INF 资源
packaging { resources { merges += "META-INF/xposed/*" } }

// 3) 模块一般不开混淆（保 keep 规则也行，但调试期纯属自找麻烦）
buildTypes { release { isMinifyEnabled = false } }
```

`minSdk` 按业务定（本项目 29，因为用到 `Context.RECEIVER_EXPORTED` 常量分支与 scoped storage 行为），
`compileSdk` / `targetSdk` 用 34 即可。

---

## 2. 生命周期与时序：90% 的「模块没反应」都出在这

`ActivityThread.handleBindApplication` 的顺序是：

```
1. new Application()
2. 反射调用 Application.attachBaseContext()
3. installContentProviders()      ← 内部对每个 provider 调 ContentProvider.attachInfo()
4. Instrumentation.callApplicationOnCreate()   ← Application.onCreate()
5. handleBindApplication 返回
```

而 **LSPosed 的模块回调（`onModuleLoaded` / `onPackageReady`）是在这之后才到的**。
于是：

- 只 Hook `ContentProvider.attachInfo` → 对「被系统直接拉起的纯 provider 进程」**永远等不到回调**（provider 早就 attach 完了）；
- 在 `onModuleLoaded` 里用 `ActivityThread.getSystemContext()` 注册接收器 → 注册出来的 Context 包名是 `android`，
  后面 App 用 `setPackage(provider 包)` 发广播会被 AMS 按包名过滤掉，**注册成功但永远收不到**。

可用的方案（按优先级，全部幂等，谁先拿到就谁生效）：

```java
// ① onPackageReady 里拿 Application Context（最常用）
ActivityThread.currentApplication()      // 反射，返回 Application

// ② 兜底一：进程已在跑、之后才 new 出 provider
hook ContentProvider.attachInfo(Context, ProviderInfo)   // 参数里第一个就是 provider 的 Context

// ③ 兜底二：Application.onCreate
hook Instrumentation.callApplicationOnCreate(Application)
```

两个细节：

- **`Chain.proceed()` 之后 chain 的状态不可依赖**，参数必须在 `proceed()` 之前取出来。
- `chain.getArg(0)` 要包 try/catch（不同 API 版本对参数访问的校验不一样）。

---

## 3. 进程名 ≠ 包名（这个坑最阴）

AOSP 上 provider 的宿主进程和包名根本不是一回事：

| provider | 包名（scope 写这个） | 实际进程名 |
|---|---|---|
| TelephonyProvider（短信） | `com.android.providers.telephony` | `com.android.phone`（sharedUserId `android.uid.phone`） |
| ContactsProvider（通话记录） | `com.android.providers.contacts` | `android.process.acore` |

所以：

- **判断 scope 只能用 `param.getPackageName()`，绝不能用进程名比对**。
  一句 `if (!pkg.equals(processName)) return;` 会让模块在所有机器上都悄无声息地不生效。
- 反过来，**需要按进程识别目标时**（例如决定「我这个进程该服务哪类数据」），要单独维护一张
  `进程名 → 目标` 的映射表，不能拿包名推。

---

## 4. 广播桥接：App ⇄ 系统进程的唯一握手通道

App 进程和 provider 进程是两个世界，没有直接句柄。最稳的桥是**有序广播 + `setResultData` 回执**
（比 AIDL/Service 简单得多，且不需要额外组件声明）。

```
App: sendOrderedBroadcast(intent.setPackage(目标包), 签名级权限)
        └─ 目标进程: BroadcastReceiver 收到 → 干活 → setResultData(JSON)
App: onReceive(resultCode, resultData) 里拿到 JSON
```

必须处理的四件事：

1. **`setPackage` 的目标必须是「接收器所在进程的本尊包名」**
   这条是 1.1.14 的核心修复。`createPackageContext("com.android.providers.telephony")` 能造出一个
   `getPackageName() == telephony` 的 Context，但动态接收器在 AMS 里登记的 filter 仍然挂在**进程本尊包**
   （`com.android.phone`）名下。用合成 Context 注册 + `setPackage(telephony)` 发 → 永远投递不到。
   所以短信那条桥的包名是 `com.android.phone`，不是 `com.android.providers.telephony`。
   同一个 uid 下，用 `com.android.phone` 的 Context 读写短信 provider 照样放行。

2. **targetSdk 33+ 注册非系统广播必须显式声明导出标记**，否则直接 `SecurityException`：

   ```java
   if (Build.VERSION.SDK_INT >= 33) {
       ctx.registerReceiver(r, filter, permission, null, Context.RECEIVER_EXPORTED);
   } else {
       ctx.registerReceiver(r, filter, permission, null);
   }
   ```

3. **用签名级自定义权限把通道锁死**，否则任何 App 都能借 provider 的 uid 读写短信/通话记录：

   ```xml
   <permission android:name="io.github.fangtianq.callsms.permission.BRIDGE"
               android:protectionLevel="signature" />
   <uses-permission android:name="io.github.fangtianq.callsms.permission.BRIDGE" />
   ```

   注册时带权限，万一某些 ROM 没自动授予自定义签名权限（注册抛异常），退回无权限注册，
   再靠 ② uri 白名单 + ③ 发送方校验两层兜底。

4. **发送方校验**用 `receiver.getSentFromPackage()`（API 34+），拿不到就放行但记日志 ——
   老系统上这个 API 不存在，硬卡会把正常调用挡掉。

另外两个实践点：

- **`ping` 探测要带完整环境信息**（`version/pkg/pid/uid/via`），排障时一眼就能看出「跑的是哪个版本的模块、注册在哪个包」。
  本项目 1.1.13→1.1.14 的定位全靠 `bridge_ready`/`ping` 里这个 `pkg` 字段。
- **回执结果统一用 JSON 字符串**（`{"ok":true,...}` / `{"ok":false,"error":"..."}`），
  `setResultData` 只能传 String，别搞自定义 Parcelable。

---

## 5. 权限模型：为什么在 provider 进程里就不用申请权限

`ContentResolver` 的权限检查在 AMS 里做，判断依据是**调用方 uid 是否等于 provider 的 owningUid**。
在 provider 进程内调用时 uid 天然相同 → 直接放行，`WRITE_SMS` / `WRITE_CALL_LOG` 这些受限权限完全不参与。

推论：

- 受限权限（`WRITE_SMS`、`WRITE_CALL_LOG`）**声明了也没用**，普通签名应用在 AMS 解析 provider 阶段就被拒
  （`Permission Denial: ... requires android.permission.WRITE_SMS`）。声明只对「ROM 放水 / 用户手动授权」有意义。
- 模块进程里能读的 provider 范围要**自己收敛**：桥接层做 uri 前缀白名单，别让通道变成「任意库任意写」的后门。
- 不要为了省事把 scope 加到 `system_server`：那里面随便一个 Hook 异常都可能是重启。

---

## 6. 多通道设计：direct / module / root 三引擎 + 粘性路由

只做一条路会在部分机型上直接失效（无 root、LSPosed 未激活、ROM 改过 provider）。
三条并列 + 自动降级，是最省心的结构：

```
顺序：上次成功的引擎（粘住） → 直连 ContentResolver → 模块广播 → su + content
```

- **粘住上次成功的通道**：首屏时直连必然因为没有 `READ_SMS` 失败一次，如果每次都先试直连，
  日志里永远有一条误导性的 `Permission Denial`（用户会以为坏了）。记住上次成功的，下次直接用它。
- **失败原因全部收集**，但只在「日志」里展示；状态栏只写「当前通道」，不要把降级详情拼到界面上。
- **「返回 0 行」必须当失败**：直连/模块通道 `update()` 返回 0 说明一行都没改，一定要抛错交给下一条通道，
  否则就是「提示修改成功、实际没改」的假成功。

通道探测（自检）要区分「超时」和「报文为空」：

```java
String r = roundTrip(ctx, pingIntent, 2000);   // 先短超时
if (r == null) { /* 进程可能没起来：先尝试拉起 provider 进程再试一次 */ }
```

---

## 7. 常见症状 → 原因 → 修法（速查表）

| 症状 | 大概率原因 | 修法 |
|---|---|---|
| LSPosed 显示模块已激活，但 scope 里毫无反应 | 用进程名比对包名（第 3 节） | 只按 `param.getPackageName()` 判 scope |
| 日志有 `module_loaded`，没有 `package_ready` | scope 没勾 / `scope.list` 写错 / 改完没重启作用域 | 检查 scope，重载模块 |
| 有 `package_ready`，接收器注册了但 App 永远「无应答」 | 注册用的 Context 包名不是进程本尊包（第 4.1 节） | 用 `currentApplication()` / `attachInfo` 给的 Context；广播 `setPackage` 也用本尊包 |
| 同样的代码，通话通、短信不通 | 两类 provider 的进程本尊包不同（第 3 节表） | 每个目标单独维护 `bridgePackage` |
| 升级 Apk 后修复没生效 | 模块代码在目标进程里，没重启进程（`autoHotReload=false`） | 重启手机，或重载模块 + `killall 进程名` |
| `registerReceiver` 抛 `SecurityException` | targetSdk 33+ 未声明导出标记 | `RECEIVER_EXPORTED` |
| 改一条记录「提示成功但没改」 | 走 `su -c content`：值里有冒号/反斜杠，命令被解析器拒掉但退出码是 0（第 8 节） | `--bind` 的值做转义，且写后回读 |
| 只有运营商短信改不动，自己新增的能改 | provider 的 `sub_id` 过滤（第 8.4 节） | 回读确认，必要时短路那段过滤 |
| 首屏状态栏一大段 `Permission Denial` | 把降级详情拼到了 UI（第 6 节） | 详情只进日志 |

---

## 8. `content` 命令（root 通道）的坑，比想象中多

这条通道很好用（不用写 C/S，直接 shell），但它是**给人看的 CLI**，不是稳定 API。

### 8.1 `--bind` 的值里有冒号 → 整条命令作废

AOSP `cmds/content/Content.java`：

```java
final List<String> split = splitWithEscaping(argument, ':');   // 按冒号切
if (split.size() != 3) {
    throw new IllegalArgumentException("Binding not well formed: " + argument);
}
```

`列:类型:值` 三段，值里出现 `https://...` 就切成 5、6 段 → 抛异常 → **整条命令完全不执行**。
而异常抛到 `main` 之后，`su` 的退出码仍然是 0，所以外部看到的是「命令成功、一条没改、不报错」。

修法：按它自己的转义规则处理值（先 `\` → `\\`，再 `:` → `\:`，顺序不能反）：

```java
static String bindArg(String column, char type, Object value) {
    String v = String.valueOf(value).replace("\\", "\\\\").replace(":", "\\:");
    return column + ":" + type + ":" + v;   // 外面再套一层 shell 单引号
}
```

`insert` 和 `update` 都要走同一个 `appendBinds()`，否则「新增带链接的短信」会静默失败。

### 8.2 不回报影响行数

`content update` / `content delete` 只返回「Update URI: ...」，**不打影响行数**。
想统计就只能自己先 `content query` 数一遍；而「先数一遍」在并发下也不准，只能当展示用。

### 8.3 Android 11+ 的 `--where` 走 Bundle 版 update

`content` 在 11+ 会把 `--where` 塞进 `extras["sql_selection"]`，走 `update(AttributionSource, Uri, ContentValues, Bundle)`。
部分 provider 对这条新通道支持不好，表现仍是「命令成功但没改」。
**按单条 `_id` 定位时，直接用 `content://sms/<id>` 这种带 id 的 URI，不要带 where** —— 这是 provider 最熟的路径。

### 8.4 provider 会在 where 后面偷偷 AND 一段条件

`SmsProvider.update/delete` 里有：

```java
String filter = ProviderUtil.getSelectionBySubIds(...);        // sub_id IN ('1','-1',…)
where = DatabaseUtils.concatenateWhere(where, filter);
int count = db.update(table, values, where, whereArgs);
```

`query` **不加**这段过滤，所以列表里看得见、却写不进去。记录 `sub_id` 为 NULL 或属于拔掉的卡时，
`_id` 明明命中也会被筛掉，`db.update` 返回 0 行。

绕法（只影响目标那一条）：把 where 提前闭合括号，让 AND 之后那段永远为真——

```sql
-- 传入:  _id = 93) OR (_id = 93
-- 拼接后: (_id = 93) OR (_id = 93) AND (sub_id IN (...))
-- AND 优先级高 → 等价于 _id=93
```

### 8.5 一定要做「写后回读」

以上四条的共同表现都是「看着成功、实际没写」。唯一可靠的判定是**写完再查一次**：

- 校验列优先选**一定会变的那个**（正文），别用号码——号码本来就没改，会造出假成功；
- 查询失败返回 -1（未知），别当成 0（没写进去）去误判；
- 回读仍不一致 → 抛错，把该记录的 `_id` / `sub_id` 带进错误信息，日志里留完整命令。

---

## 9. 诊断与日志：给自己留后路

模块跑在别人的系统进程里，出问题只能靠用户贴日志。所以日志要**结构化、可 grep、能自证版本**：

```
module_loaded process=com.android.phone api=101 framework=...
package_ready pkg=com.android.providers.telephony process=com.android.phone
hook_registered Instrumentation.callApplicationOnCreate pkg=...
hook_registered ContentProvider.attachInfo pkg=...
bridge_ready via=package_ready pkg=com.android.phone pid=3084 uid=1001 version=1.1.14
```

看这五行的存在性与字段就能定位到第 2/3/4 节里的哪一环断了。
App 侧的「自检」再把 ping 的返回原样展示（`version/pkg/pid/uid/via`），
用户截图就能说明「跑的是哪个版本、注册在哪个包」。

再加一个**进程内环形日志**（几百条足够），现场没有电脑时用户能直接在 App 里看错误原因。

给用户的升级说明里必须写清：**模块代码的修复要重启手机（或重载模块 + 重启 provider 进程）才生效**，
否则他会以为你没修好。

---

## 10. 发布：签名、tag 格式、以及 GitHub Release 的排序坑

### 10.1 固定 keystore

CI 每次构建都会新生成 debug keystore，导致「本地包」和「CI 包」签名不同，用户每次升级都得卸载重装。
把 keystore 放进仓库（debug key 即可，自用侧载没有风险），`release` 构建固定用它：

```kotlin
val fixedKeystore = rootProject.file("keystore/xxx.jks")
signingConfigs { if (fixedKeystore.exists()) create("release") { storeFile = fixedKeystore; /* ... */ } }
```

### 10.2 官方模块仓库的 Release

- 仓库名必须是**包名**：`Xposed-Modules-Repo/<applicationId>`
- Release 的 **tag 必须写成 `<versionCode>-<versionName>`**（如 `16-1.1.14`），官网靠这个解析版本号与排序；
- Release 里附 APK，官网索引由官方 `modules` 仓库定期重建，**延迟几小时到 3 个工作日**，改不动也急不来。

### 10.3 Release 列表的排序（1.1.14 踩的坑）

GitHub Release 的 `created_at` **等于它所指 tag 对应 commit 的 committer date**，不是创建时间。
如果所有 tag 都打在同一个老提交上（官方仓库只有一次 README 提交时就是这样），
所有 release 的 `created_at` 会完全相同，列表退化成**按 tag 名字符串倒序**：

```
8-1.1.6  >  7-1.1.5  >  16-1.1.14  >  14-1.1.12    ← 单数字开头的旧版本永远压在上面
```

两个可用做法：

1. **发版前先在官方仓库推一个提交**（改 README 就行），让新 tag 指向新提交 → `created_at` 变新 → 排到最前；
2. 已经乱了的话：把旧 tag 重指到新提交，**删掉 release 重建**（`PATCH target_commitish` 会 Validation Failed，
   重建 tag 也改不了 `created_at`，只能删了重建），APK 从源码仓库的 release asset 下载后原样重传。

另外，`versionCode` 迟早会过 100，那时字符串排序又会失效（`100-` < `20-`）。
真要长期稳定，就得接受「官方仓库每次发版留一个提交」这个习惯。

---

## 11. 复用到新模块的清单

抄本项目当骨架时，按顺序改这些地方：

1. `applicationId` / `namespace`
2. `META-INF/xposed/scope.list`：目标进程的**包名**
3. `META-INF/xposed/java_init.list`：入口类全名
4. `Target`（或等价枚举）：`providerPackage`（scope）、`providerProcess`（进程名）、**`bridgePackage`（进程本尊包）**、uri、列名
5. `Bridge`：action、签名级权限名、extra key
6. `ProviderBridge.allowedUri()`：uri 白名单（**必须收窄**）
7. `ModuleEngine.baseIntent()`：`setPackage(bridgePackage)`
8. `AndroidManifest`：`<permission protectionLevel="signature">` + `<uses-permission>` 自引用
9. 固定 keystore + CI tag 规则 + 官方仓库 tag 格式

---

## 12. 心态上的三条

1. **不要猜，去读 AOSP 源码。** 本项目最后两个真凶（`--bind` 冒号、`sub_id` 过滤）都是翻
   `Content.java` / `SmsProvider.java` 读出来的，任何「大概是权限问题」的猜测都错了方向。
2. **异步通道里，「没报错」不等于「成功」。** 退出码、返回值、回执 JSON 都可能骗人，只有回读数据库不会。
3. **日志里带上版本号和包名。** 用户贴的一张截图，值不值得信，全看这两项。

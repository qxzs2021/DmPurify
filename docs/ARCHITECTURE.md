# LSPosed 模块工程架构

本文档总结的是通用工程模式：Hook 生命周期管理、配置系统、日志系统、多进程处理、构建流程。
不包含针对具体宿主 App 的业务 Hook（界面元素定位、第三方 SDK 回调链等）——那部分是对特定 App 的逆向产物，依赖对方的类名/方法签名，公开时效性差，也不构成可复用的架构经验。

## 目录

1. 模块骨架
2. 多进程处理
3. Hook 生命周期与状态上报（HookKit）
4. 懒加载补装（门铃模式）
5. 配置系统设计
6. 日志系统设计
7. 构建流程设计
8. 踩过的坑（设计教训）

## 1. 模块骨架

一个 LSPosed 模块的最小骨架：

```
AndroidManifest.xml      # xposedmodule / xposedminversion / xposedscope 等 meta-data
assets/xposed_init       # 入口类全限定名，一行文本
src/.../Init.java        # 实现 IXposedHookLoadPackage
```

`xposed_init` 里写的类名会被 LSPosed 框架通过反射加载，不经过正常的 Application 启动流程，所以：

- 不能在类的静态初始化块里做重活（I/O、反射探测），框架加载这个类的时机早于宿主自身的很多初始化。
- `handleLoadPackage` 对同一个进程只会被调用一次。模块内部所有的"只装一次"逻辑都要以这次调用为准，不能假设还有第二次机会。

## 2. 多进程处理

LSPosed（以及大多数基于 Xposed API 的框架）对一个 App 的注入是按进程生效的：只要进程的包名在 scope 里，这个进程的 `handleLoadPackage` 就会被调用——包括 App 自己拆出来的子进程（下载、补丁、远程服务等）。

关键认知：`XC_LoadPackage.LoadPackageParam.packageName` 在所有进程里都是同一个值；真正区分进程的是 `processName`（带 `:xxx` 后缀）。只用 `packageName` 判断"是不是目标"，会导致子进程也装上一整套为主进程设计的 UI/业务 Hook——不仅浪费，还可能在子进程里访问不存在的 Context、重复写同一份配置文件。

```java
static boolean isMainProcess(XC_LoadPackage.LoadPackageParam lp) {
    String p = lp.processName;
    return p == null || p.equals(lp.packageName);
}
```

设计原则：跟进程无关的防护类 Hook（反检测、反热更新）在所有进程都装；依赖 Context、会写文件、有 UI 的 Hook 只在主进程装。

## 3. Hook 生命周期与状态上报（HookKit）

LSPosed 模块最容易踩的坑不是"Hook 装不上"，而是装上了但不报错，日志却显示一切正常——`findAndHookMethod` 本身成功执行，不代表目标方法真的会被调用到。常见原因：目标类没加载、方法签名跟预期不符、方法从未被执行路径触碰。

解决思路是把每个 Hook 点的状态拆成四种，显式上报，而不是"try 成功就算 OK"：

| 状态 | 含义 |
|---|---|
| REG（已注册） | `findAndHookMethod` 调用成功 |
| MISS（缺失） | 目标类/方法不存在（ClassNotFoundException 等） |
| FIRE（已触发） | 挂上的回调真的被执行过至少一次 |
| FAIL（失败） | 注册过程抛出非"类缺失"的异常 |

```java
final class HookKit {
    static void reg(String key, String label) { ... }            // 注册成功
    static void miss(String key, String label, String why) { ... } // 类/方法缺失
    static void fail(String key, String label, Throwable t) { ... }// 其它异常
    static void fire(String key, String label) { ... }            // 回调被执行
}
```

设置页/状态页只看 REG 是不够的——"注册成功"和"在真实业务路径上被触发过"是两件事，必须分开展示，否则用户看到一片绿但功能其实没生效，排查时无从下手。

## 4. 懒加载补装（门铃模式）

`handleLoadPackage` 触发的时间点，不保证目标类已经被宿主加载。如果直接 `findClass` 失败就放弃，这个 Hook 点就永久失效了（宿主启动早期很多业务类确实还没加载）。

解决方式是"挂一个门铃"：Hook `ClassLoader.loadClass`，当目标类名第一次被加载时，立刻尝试补装：

```java
static void retryWhenLoaded(String key, String clsName, String label,
                            ClassLoader cl, Runnable rebind) {
    synchronized (sPending) {
        sPending.add(new Pending(key, clsName, label, cl, rebind));
    }
    installDoorbell(cl); // 只装一次：Hook ClassLoader.loadClass
}
```

门铃本身的实现要注意性能：`loadClass` 是进程里最热的调用路径之一，待办表为空时必须第一行就返回，不能在热路径上做任何多余判断。

配套的"只装一次，但允许失败重试"模式：每个子 Hook 用独立的 `volatile boolean` 标记是否已成功，失败的下次重试，成功的永远跳过（避免同一个方法被重复 Hook，导致回调链执行多次）：

```java
if (!sHookAOk) {
    try {
        // ... findAndHookMethod ...
        sHookAOk = true;
    } catch (Throwable t) {
        // 类缺失 → 挂门铃；其它异常 → 只上报，重试没有意义
    }
}
```

## 5. 配置系统设计

### 5.1 存储位置的选择

模块与宿主通常是两个不同的 UID，默认互相看不到对方的私有目录。常见的几种跨进程配置方案都有各自的代价：

- 公共存储（/sdcard）：需要存储权限；在一些厂商 ROM 上，模块进程和宿主进程对同一文件的可读写权限会不一致（UID/SELinux 策略不同），导致"文件存在但读不到"这类诡异状态。
- 广播 / ContentProvider 跨进程通信：依赖对方进程存活，模块进程被杀后配置读写直接失败。
- XSharedPreferences：某些厂商的 SELinux 策略会直接拦掉模块对宿主 SharedPrefs 的只读访问。

更稳的做法：让宿主进程自己读写宿主的私有目录（filesDir），模块只在以 Hook 形式"借用"宿主进程的身份去访问这份私有文件。这样不需要任何存储权限，也不依赖模块进程存活。

### 5.2 读不到 ≠ 不存在

这是配置系统设计里最容易出错、后果也最严重的一条铁律：
一次读取失败（文件临时不可读、解析异常、Context 还没就绪）绝不能被当作"配置不存在"去用默认值覆盖，否则一次短暂的读失败就会让所有用户的所有配置瞬间重置。

```java
/** 读全部键值；读失败返回 null（不是空 map），调用方必须区分。 */
public static Map<String, String> loadAll() { ... }

/** 只在确认文件真的不存在时才创建默认配置。 */
public static void ensureDefaultOnAppSide() {
    Map<String, String> current = loadAll();
    if (current != null && !current.isEmpty()) return;           // 已存在，不碰
    if (current == null && hasReadableStoreFile()) return;       // 读不到但文件存在，不覆盖
    // 走到这里才是真的"文件不存在"，可以安全创建默认值
}
```

### 5.3 原子写

写配置文件要防止"写一半被杀进程"导致文件损坏。标准模式是"写临时文件 + rename"：

```java
File tmp = new File(dir, "config.json.tmp." + pid + "." + nanoTime());
// ... 写入 tmp，flush，fsync ...
if (tmp.renameTo(targetFile)) {
    return true; // rename 是原子操作：读者要么看到旧文件，要么看到新文件
}
// rename 失败：保留旧文件，绝不删除后再重试
```

关键点：rename 本身就会原子地替换已存在的目标文件，不需要（也不应该）先手动删除旧文件。先删后 rename 之间如果进程被杀或者 rename 失败，配置就彻底丢了——这类"写入失败导致数据丢失"的 bug 往往要等大规模出问题才会被发现。

写入后建议回读校验一次，内容不一致按失败处理，而不是信任"写入调用没抛异常"。

### 5.4 高频读路径的性能

配置会被 Hook 在高频调用路径上频繁读取（每次广告展示、每次页面渲染都可能查一次开关）。如果每次读都要么加锁、要么拷贝整个 Map、要么读盘，在主线程 Hook 里就是实打实的卡顿。

推荐模式：用一个 `volatile` 引用指向不可变的快照 Map，读路径直接返回这个引用（零锁、零拷贝、零 IO）；只有写入成功或者后台定时任务刷新时，才整体替换这个引用：

```java
private static volatile Map<String, String> SNAPSHOT = Collections.emptyMap();

public static Map<String, String> loadAll() {
    return SNAPSHOT; // 读路径：一次 volatile 读，没有锁，没有拷贝
}

private static void publishSnapshot(Map<String, String> fresh) {
    SNAPSHOT = Collections.unmodifiableMap(new HashMap<>(fresh)); // 写路径：整体替换引用
}
```

## 6. 日志系统设计

### 6.1 主线程绝不能同步写文件

宿主启动早期，存储权限、存储链路可能都还没就绪，这时候做同步文件 I/O 有可能长时间阻塞——表现为"日志打到某一行就断"，后续初始化全部卡住。所有文件写入必须丢到后台线程的队列里：

```java
private static final BlockingQueue<Runnable> sLogQueue = new LinkedBlockingQueue<>();
// 单独的后台线程串行消费队列，日志调用方（包括 Hook 内部）永远不阻塞
```

队列设置一个积压上限，超过时只丢弃"写文件"这一步，不影响 LSPosed 自带的日志通道——两条日志链路要互相独立，一条堵了不能连累另一条。

### 6.2 失败退避，而不是永久关闭

一次写文件失败（比如 Context 还没就绪）不代表以后永远失败。把"失败一次就永久停写"换成指数退避：

```java
private static void noteFileFailure() {
    sFileFailStreak++;
    long delay = BASE_MS * (1L << Math.min(sFileFailStreak, 6));
    sFileRetryAt = System.currentTimeMillis() + Math.min(delay, MAX_BACKOFF_MS);
}
// 写入成功后清零计数，恢复正常频率
```

### 6.3 文件轮转

日志文件设一个大小上限，超过后轮转成 `.1` 文件，避免无限增长吃满存储。

## 7. 构建流程设计

不依赖 Gradle、追求离线可复现构建时，流程大致是：

```
javac（源码 + Android SDK + Xposed API jar）
  → d8（class 转 dex）
  → aapt2 compile + link（资源 + Manifest 打包成未签名 APK）
  → 把 dex 塞进 APK（zip 操作）
  → zipalign
  → apksigner 签名
```

几个值得记录的细节：

- 版本号单一来源：版本名/版本号只在一个 Java 常量类里定义，构建脚本从源码里正则提取出来，写回 Manifest；避免 Manifest、构建脚本、日志里的版本号散落在多处、逐渐对不上。
- 工具链路径的查找顺序：优先读环境变量，其次探测常见安装路径，最后再退回写死的路径兜底，不要求所有协作者的目录结构完全一致。
- ASCII 路径：部分版本的 aapt2 在包含非 ASCII 字符的路径下表现不稳定，构建用的临时目录建议强制使用纯 ASCII 路径。
- 产物隔离：每次构建用独立的临时目录，避免上一次构建残留的 `.class` 文件混进这一次的产物里。

## 8. 踩过的坑（设计教训）

按严重程度排序，这些是实践中真实导致过"全部功能同时失效"级别故障的设计错误：

1. 把"读取失败"和"配置不存在"混为一谈，用默认值覆盖了用户已有的配置（见 5.2）。
2. rename 前先手动删除旧文件，把本来原子的操作拆成了两步，中间出问题就丢数据（见 5.3）。
3. "已注册"当成"已生效"，Hook 调用成功但从未被业务路径触发，状态页却显示一切正常，排查时无从下手（见 3）。
4. 一次 I/O 失败就永久关闭文件日志，还连带影响了本该独立的其它日志通道（见 6.2）。
5. 只按包名判断目标进程，导致所有子进程都装了一整套只该在主进程生效的 Hook（见 2）。
6. "安装成功"和"开关生效"耦合在一起——一个全局总开关的默认值如果设计不当（比如默认关闭且没有 UI 入口），会让其它本该独立生效的功能全部被连带卡住。开关之间应该互相独立，谁读哪个键就只受那个键影响。

---

本文档描述的是通用工程模式，具体 Hook 目标（类名、方法签名、业务逻辑）因宿主 App 版本而异，且随上游更新随时失效，不在此文档范围内。

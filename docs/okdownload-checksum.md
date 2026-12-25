# OkDownload 摘要校验与文件复用

`OkDownload` 新建任务和普通 `FileCallback` 下载默认保存到应用内部的 `files/okdownload` 目录，使用前需先调用 `OK.getInstance().init(application)`。该目录随应用卸载而删除；如需把文件交给其他应用访问，应使用配置了相应路径的 `FileProvider` 并授权读取。可以通过 `OkDownload.getInstance().setFolder(path)` 设置 OkDownload 新建任务的默认目录，或使用 `task.folder(path)` 指定单个任务的目录；普通下载通过 `FileCallback` 构造参数指定目录。

默认目录调整只影响之后新建的任务。已保存并通过 `restore(progress)` 恢复的任务仍使用记录中的原路径，旧文件不会自动迁移或删除；需要改目录时，请在任务停止后配置新目录并再次 `save()`，原断点不会迁移。普通 `FileCallback` 的默认路径也改为内部目录，但不受 `OkDownload.setFolder()` 影响；原公共目录的文件不会自动迁移或用于默认路径的复用。普通下载与 OkDownload 不共用路径占用保护，避免同时写入同一个目标文件。

在 `save()` 前为任务配置期望摘要。`checksum(String)` 使用 32 位十六进制 MD5；指定 `ChecksumAlgorithm.SHA_256` 时使用 64 位十六进制摘要，摘要不区分大小写。摘要格式或算法无效时，任务启动后通过 `DownloadListener.onError(Progress)` 报告，`progress.exception` 为包含错误原因的 `IOException`；请在启动前注册监听器。修正摘要后需再次调用 `save()`，再启动任务。

已有保存记录的任务配置了无效摘要时，`save()` 保留原记录和断点，当前进程内启动会报告错误；进程重启后恢复的是原先保存的配置。新任务可以保存无效配置，恢复后启动仍会报告错误。无论哪种情况，都应修正摘要后重新保存并启动。

```java
DownloadTask task = OkDownload.request("app-update", OK.<File>get(url))
        .folder(downloadDir.getAbsolutePath())
        .fileName("app.apk")
        .checksum(ChecksumAlgorithm.SHA_256, expectedSha256)
        .register(listener)
        .save();
task.start();
```

## 断点续传

断点续传默认启用，不需要额外设置开关，也不要自行设置 `Range` 或 `If-Range` 请求头。普通下载和配置摘要的下载都支持暂停后继续；配置摘要不是使用断点续传的前提。

首次创建任务时使用稳定且唯一的 `tag`，指定保存目录和文件名，在 `start()` 前调用 `save()`。下面的 `listener` 是已创建的 `DownloadListener`：

```java
String tag = "app-update";
DownloadTask task = OkDownload.request(tag, OK.<File>get(url))
        .folder(downloadDir.getAbsolutePath())
        .fileName("app.apk")
        // 可选：提供预期摘要，完整下载后校验文件。
        .checksum(ChecksumAlgorithm.SHA_256, expectedSha256)
        .register(listener)
        .save();

task.start();  // 首次下载
// 用户暂停时：task.pause();
// 用户继续时：task.start();
```

同一进程内，`pause()` 后对同一个任务调用 `start()` 即可尝试续传。进程结束后，先初始化 OK，再从数据库恢复已保存的任务，重新注册监听器并启动：

```java
Progress saved = DownloadManager.getInstance().get("app-update");
if (saved != null) {
    DownloadTask task = OkDownload.restore(saved);
    task.register(listener);
    task.start();
}
```

示例使用的类型包括 `top.jessi.okgo.OK`、`top.jessi.okgo.db.DownloadManager`、`top.jessi.okgo.model.Progress`、`top.jessi.okgo.model.ChecksumAlgorithm`、`top.jessi.okserver.OkDownload`、`top.jessi.okserver.download.DownloadTask` 和 `top.jessi.okserver.download.DownloadListener`；`File` 使用 `java.io.File`。恢复前请确认任务记录、目标文件或半成品仍存在，且应用对保存目录有读写权限。数据库读取及 `save()` 涉及磁盘操作，应避免阻塞主线程。

服务端需要正确支持字节范围请求，才能从中断位置续传；如果忽略 `Range` 并返回 `200`，任务会从头下载。临时网络故障按下述配置自动重试；重试耗尽、其他错误或进程重启后，需要由调用方再次调用 `start()`。`restart()` 是从头重新下载，`remove()` 会删除任务记录，因此不要用它们代替暂停和继续。普通下载无法仅凭文件长度确认服务端文件是否发生变化；需要验证最终内容时应配置可信的预期摘要。

### 临时故障重试

普通下载与摘要下载都支持在请求上设置 `.retryCount(3)` 和 `.downloadRetryDelay(2000)`；分别表示每个地址的额外重试次数和重试等待毫秒数。未设置时沿用全局重试次数和默认 2000 毫秒等待；次数或等待时间为 0 时分别表示不重试或不等待。

DNS 解析失败、连接异常、超时和响应体读取失败等会按次数重试。响应体重试会从该次请求的起点重新读取，不会把已读取的字节重复追加；摘要任务最终仍会校验完整文件。暂停、删除或重启任务会取消当前请求和等待中的重试。重试等待期间会占用一个 OkDownload 下载线程。

请求阶段在当前 host 的临时故障重试耗尽后，可继续尝试配置的请求级备用 hosts；响应体读取失败的重试耗尽后直接报告错误。HTTP 错误响应、摘要不匹配和本地文件写入错误不会按上述规则自动重试；重试次数耗尽后触发 `onError`。摘要下载遇到多个短 `206` 分段时，每个分段分别使用重试次数。

### 更新失效的下载地址

签名 URL 可能在任务暂停或进程退出期间过期。业务从自己的接口获取新 URL 后，用同一个任务 tag 和新请求调用 `OkDownload.request()`。库会查找内存任务或数据库记录，并在 `save()` 时保存新地址：

```java
DownloadTask task = OkDownload.request(tag, OK.<File>get(freshUrl))
        .folder(downloadDir.getAbsolutePath())
        .fileName("app.apk")
        .checksum(ChecksumAlgorithm.SHA_256, expectedSha256)
        .register(listener)
        .save();
task.start();
```

新地址必须由调用方确认指向相同的预期文件。目标路径和摘要与已保存的任务一致时，摘要任务可保留断点并在完成后验证完整内容；没有摘要的任务更换 URL 会清除已保存的下载进度并从头下载。保存不同的有效摘要或目标路径也会废弃原断点。新请求应重新配置所需的请求头、客户端和备用 hosts；停止的任务会采用新请求配置，运行中的相同 URL 任务继续使用原请求。请求需要能够序列化，自定义客户端等瞬态配置不会随进程重启恢复。任务运行或排队时传入不同 URL 会抛出异常，应等待停止或先暂停。`refreshRequest()` 仍可用于已保存且停止的摘要任务，它会立即持久化新请求。

库无法自行知道如何取得业务的新 URL，也不会在 `401` 后自动刷新；调用方应从业务接口取到新地址后重新请求任务。恢复时仍会检查服务端续传响应和最终摘要；若服务端返回不兼容的 `206`，任务会清除断点并回调错误，需再次 `start()` 从头下载。

## 请求级备用 hosts

传入 `OkDownload` 的显式 URL 请求可通过 `addHosts()` 配置备用地址，普通下载和摘要下载都适用。例如：

```java
DownloadTask task = OkDownload.request("app-update", OK.<File>get(url)
        .addHosts(Arrays.asList("https://backup1.example.com", "https://backup2.example.com"))
        .retryCount(2))
        .folder(downloadDir.getAbsolutePath())
        .fileName("app.apk")
        .checksum(ChecksumAlgorithm.SHA_256, expectedSha256)
        .register(listener)
        .save();
task.start();
```

示例中的 `Arrays` 来自 `java.util.Arrays`。备用地址只填写协议、主机和可选端口，原路径及查询参数会保留；HTTPS 请求不能切换到 HTTP。请求建立或获取响应时发生临时网络异常，会先按 `retryCount` 重试当前地址，再切换下一个。收到 HTTP 错误响应或响应体下载中断时，不会因此自动切换 host。

切换时会移除显式设置的 `Host`、`Authorization`、`Proxy-Authorization` 和 `Cookie` 请求头；实际 Cookie、拦截器及 TLS 行为取决于所用的 `OkHttpClient`。各备用地址应提供相同文件并正确处理鉴权。这里配置的是请求级备用地址，不能依赖 OkDownload 自动切换全局 `OK.addHosts(...)` 主机池。

## 行为说明

- 启动摘要任务时先检查摘要参数；参数无效时不访问目标文件或发起下载请求，并通过 `onError` 报告。已知目标路径时，`start()` 在下载线程验证同名文件。匹配则不发请求，通过原有主线程 `onFinish(File, Progress)` 返回目标文件；`FINISH` 任务再次启动也会重新检查。缺失或不匹配就下载，读取错误走 `onError`。响应自动命名时，需要先获取响应头才能检查同名文件。
- 新数据只写入目标同目录的独立 `.part` 文件，通过完整摘要校验才替换成品。校验失败时 `progress.exception` 为 `ChecksumException`，旧成品保留，坏断点废弃，下次手动 `start()` 从头下载。文件提交失败时不报告成功。
- 提交前先保存完整断点；保存失败时不替换成品。目标文件替换成功后，即使最终完成状态写入数据库失败，也会报告成功并记录日志：数据库记录可能暂时不是 `FINISH`，恢复后再次 `start()` 会校验目标文件并尝试更新状态。文件替换和数据库写入不能作为同一个原子操作。
- `pause()` 保留断点；重启进程后，从 `DownloadManager` 读取任务并使用 `OkDownload.restore(progress)` 后再调用 `start()`。恢复时核对文件实长和保存的偏移，使用 `Range` 请求；有强 ETag 时附带 `If-Range`。服务端返回完整 `200` 时从头写入，不会追加；无效的 `206` 或续传 `416` 清除断点并回调错误。
- `restart()` 丢弃断点并强制重新下载，仍保留旧成品直到新文件校验通过。更换有效摘要或目标路径后需再次 `save()`，旧断点不再使用。`remove(false)` 清理任务半成品并保留成品；`remove(true)` 还会尝试删除成品，包括复用的文件。
- 同一进程内，摘要任务的目标路径受保护直到主线程的成功监听器返回。在此期间，其他 `OkDownload` 任务写入同一目标会收到路径占用错误。需要把文件交给另一个线程长期使用时，可在回调内打开文件或保存独立副本。
- 摘要任务派发完成进度和 `onFinish` 期间，重复调用 `start()` 不会开始新尝试，也不会影响当前成功回调；需要强制重新下载时可调用 `restart()`。完成回调返回后再调用 `start()` 会重新校验目标文件。
- 页面重建时，可以为同一运行中任务重新注册监听器，按原配置再次调用 `save().start()`。进程重启后使用相同 `tag` 重新请求，目标路径、算法和摘要相符时可继续已有摘要断点，即使签名 URL 已变化。首次文件名由响应决定的已保存任务也可使用 `restore(progress)` 保留已解析出的路径。
- 普通任务和摘要任务都可以在 `pause()` 返回后更换目录或文件名，再调用 `save().start()`。运行或排队期间修改目标会抛出 `IllegalStateException`。新配置保存成功后才会清理旧摘要断点。
- 路径占用检查忽略大小写，兼容 exFAT 等存储卷。在区分大小写的卷上，两个仅大小写不同的路径也需要错开下载。
- 摘要下载直接执行请求创建的 `Call`。覆盖 `getRawCall()` 并调用 `super.getRawCall()` 的子类可继续设置单次超时。完全自行构造 `Call` 的子类应使用 `client.newCall(configureRawRequest(rawRequest))`，以便带上本次续传的请求头和摘要下载标记。
- 一次 `206` 成功响应只覆盖剩余文件的一部分时，任务会从该段末尾的下一字节继续请求，并在文件完整后校验摘要。响应体在声明的分段末尾之前断开时，任务保留断点并报告读取错误。
- `getTaskMap()` 返回只读的实时视图；这是相对旧版可修改 Map 的不兼容变化。原先直接修改 Map 的调用方需要改用 `request()`、`restore()`、`removeTask(tag)` 或 `task.remove(...)`，以保证运行中的任务被正确停止。通过 `removeTask(tag)` 注销内存任务时会停止旧执行并保留数据库记录与文件；需要删除记录时用 `task.remove(...)`。普通下载重新启动时会等待上一次执行释放文件，等待时间可能包括正在进行的网络读取。
- 普通下载续传时会核对 `Content-Range`、响应长度和本地断点文件长度；文件长于已保存的偏移时，先截断多余部分再续传，短于偏移则报告断点错误。服务端返回 `200` 时从头写入。已保存的偏移、总长度、本地文件长度和 `416` 响应的 `Content-Range: bytes */长度` 均一致时，按完成处理；其他无效响应进入错误回调。普通下载不校验文件摘要，无法仅凭长度确认远端文件在续传期间没有变化。

未配置摘要时，任务使用普通下载流程。此能力不会根据 `Content-MD5` 推断摘要，也不扫描目录或监听网络恢复。数据库从 v1 升级到 v2 时只给下载表追加字段，不重建已有任务表。

## 建议真机验收

- 分别用正确和错误的 MD5、SHA-256 下载。检查本地命中无 GET、只有一次 `onFinish`，以及文件被替换或损坏后再次 `start()` 不会直接报告完成。
- 分别使用长度错误、非十六进制字符、空摘要和空算法，确认启动后通过 `onError` 返回参数错误且未发起下载；检查已有断点和成品，随后修正摘要、重新保存并启动，再检查恢复任务时的行为。
- 目标已有旧成品时，中断并恢复下载；验证摘要错误的回调、断点清理、旧成品不变，以及随后手动 `start()` 能重新下载。
- 下载一半杀进程后恢复，分别验证正确 `206`、忽略 Range 的 `200`、错误 `Content-Range` 和 `416`；用未知长度响应验证完整性仍由摘要决定。
- 普通下载中断后，分别让本地文件长度大于、等于和小于数据库偏移，再验证续传内容及错误回调。
- 在本地校验、下载或最终校验阶段执行 `pause()`、`restart()` 和 `remove()`，检查旧尝试不会提交成品或派发 `onFinish`；用两个 `tag` 并发写同一目标确认冲突行为。
- 在摘要任务的完成进度回调中重复调用 `start()`，检查本次 `onFinish` 只触发一次；在完成回调返回后再次调用 `start()`，检查目标文件会重新校验。
- 从含下载、上传、缓存和 Cookie 数据的 v1 应用直接升级，确认既有记录保留，未配置摘要的下载和上传行为不变。
- 阻塞主线程交付，令两个不同摘要的任务先后写入同一路径，在第一个任务的 `onFinish` 里核对文件内容。普通下载慢速读取时连续调用 `restart()`、`pause()`、`start()`，检查最终只交付最后一次执行。
- 注销运行中任务并立即以相同 `tag` 创建不同目标的任务，检查数据库中始终是新任务的路径和摘要。重复保存相同配置、冷启动修改摘要后重建任务，以及连续收到多个短 `206` 分段时，分别检查 GET 次数、旧半成品和后续请求偏移。
- 分别模拟文件替换前和替换后的数据库写入失败，以及替换前后进程退出；检查成品、回调与断点，恢复数据库后重新启动任务并确认状态修复。

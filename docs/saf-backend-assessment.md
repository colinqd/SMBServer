# SAF（Storage Access Framework）改造工作量评估

> 适用对象：SMBserver（`com.example.smbserver`）当前阶段 3 实现
> 结论一句话：**如果只是“能用 SAF 选目录”，已经做完了；如果要“文件 IO 全部走 SAF”，约 3.5～6 人日、新增 500～700 行、改造 200～300 行。**

## 1. 现状

当前文件层 `AndroidFileAdapter` 直接使用 `java.io.File` + `RandomAccessFile`，共享根是一个**绝对路径字符串**。

SAF 只用于一件事：用户在“添加共享”里选目录后，用 `DocumentsContract.getTreeDocumentId` 把 tree URI 反解成真实路径回填文本框（`StorageUtils.resolveTreeUri`）。

这意味着：

- ✅ 随机读写、`seek`、`setLength`、`lastModified`、目录列表全部是原生语义，性能最好。
- ❌ `Android/data`、`Android/obb` 无法共享（分区存储硬豁免，即使有 MANAGE_EXTERNAL_STORAGE 也不行）。
- ❌ 共享根必须是“能反解出绝对路径”的目录；纯 SAF 场景（如其它 App 导出的 DocumentProvider、部分 OTG 卷）反解不出路径就无法共享。
- ❌ 依赖 MANAGE_EXTERNAL_STORAGE，Google Play 上架会被拒。

## 2. SAF 能带来什么

| 收益 | 说明 |
|---|---|
| 可共享 `Android/data`、`Android/obb` | 用户手动授权对应子目录即可 |
| 可共享 SD 卡 / OTG U 盘 | 通过卷的 tree URI，不依赖 `/mnt/media_rw` 可读性 |
| 不再需要 MANAGE_EXTERNAL_STORAGE | 更符合 Play 政策与国内商店审核 |
| 跨 App 文档提供者 | 理论上能共享其它 App 暴露的目录 |

## 3. 必须付出的代价（按严重程度排序）

1. **随机写几乎不可用。** `ContentResolver.openFileDescriptor(uri, "rw")` 取到的 `ParcelFileDescriptor` 在多数 Provider 上**不支持真正的随机写**（尤其 `MediaStore`、云盘 Provider）。SMB 的 WRITE 是带 `Offset` 的随机写，只能退化为「读全量 → 改区间 → 整文件回写」或「写临时文件 → rename 替换」。大文件（>100 MB）会明显卡顿并放大 IO。
2. **目录遍历开销大。** `DocumentFile.listFiles()` 每层都要跨 Binder；`DocumentsContract.buildChildDocumentsUriUsingTree` + `query` 稍好但仍是一次 IPC/子项。大目录首次 `QUERY_DIRECTORY` 会从毫秒级变成百毫秒～秒级，需要缓存。
3. **元数据残缺。** `size` 可能为 `null`（拿不到就返回 0，客户端会当成空文件）、`lastModified` 精度常常只有秒甚至为 0；`FILE_BASIC_INFORMATION` 里的创建/访问时间基本填不出来。
4. **语义映射变多。** `rename`（SAF 的 `renameTo` 跨目录常失败，需 copy+delete）、`delete-on-close`、`FILE_SUPERSEDE` 截断、大小写不敏感比较、`FILE_ATTRIBUTE_READONLY`，都要逐条重新映射成 NTSTATUS。
5. **性能与并发。** 每次操作都要拿 URI、做权限检查；句柄层需要按 URI 缓存 `ParcelFileDescriptor`，并处理 Provider 端文件被外部删除（`STATUS_FILE_CLOSED` / `STATUS_DELETE_PENDING`）。
6. **持久授权生命周期。** `takePersistableUriPermission` 有数量上限，用户“清除数据”或换机后 URI 失效，需要启动时校验并提示重新选择。

## 4. 改造方案（推荐的双后端抽象）

```
interface FileBackend {
    fun normalize(relPath: String): String?          // 路径沙箱校验
    fun stat(relPath: String): Entry?                // size/mtime/attrs
    fun list(relPath: String): List<Entry>
    fun mkdir(relPath: String): Boolean
    fun delete(relPath: String): Boolean
    fun rename(from: String, to: String, replace: Boolean): Boolean
    fun open(relPath: String, mode: OpenMode): Handle?
    fun read(handle: Handle, offset: Long, len: Int): ByteArray?
    fun write(handle: Handle, offset: Long, data: ByteArray): Int
    fun truncate(handle: Handle, size: Long): Boolean
    fun flush(handle: Handle)
    fun close(handle: Handle)
    fun space(): Pair<Long, Long>                     // free, total
}
```

两个实现：

- `FileSystemBackend`：把现在 `AndroidFileAdapter` 的逻辑搬进去，行为不变（默认路径）。
- `SafBackend`：`DocumentFile` / `DocumentsContract` + `ParcelFileDescriptor`，写操作走「临时文件 + rename 替换」，读操作尽量流式。

上层 `SmbProtocolHandler` 只依赖 `FileBackend`，共享配置增加一个字段 `backendType`（`path` / `saf`）+ `treeUri`。

## 5. 工作量拆解

| # | 任务 | 人日 | 规模 |
|---|---|---|---|
| 1 | 抽 `FileBackend` 接口 + 把现有逻辑改为 `FileSystemBackend`，保持行为不变 | 0.5～1 | ~150 行改 |
| 2 | `SafBackend` 基础：URI 解析、逐层文档定位、stat/list/mkdir/delete | 1.5～2 | ~300 行新 |
| 3 | 随机读写适配（PFD + 临时文件替换 / 全量回写）+ 截断 + flush | 0.5～1 | ~120 行新 |
| 4 | 语义对齐：rename 降级、mtime/size 缺失、只读属性、大小写、delete-on-close | 0.5～1 | ~100 行改 |
| 5 | 共享配置/UI：SAF 模式开关、授权过期提示、存量共享迁移 | 0.5 | ~80 行改 |
| 6 | 回归测试：协议级（现有 `tools/smb2_test_client.py` 直接复用）+ 真机多 ROM | 0.5～1 | 测试脚本 ~100 行 |
| | **合计** | **4～6.5 人日** | **新增 ~600 行 / 改 ~330 行** |

风险预留：`Android/data`、OTG、云盘 Provider 这三类环境的实际可用性只能真机验证，若其中任一不支持随机写，需额外 0.5～1 人日做降级策略。

## 6. 实施顺序建议

1. **先做第 1 步（抽象层）**，它本身不改变任何行为，却能让后面所有改动都可回退。
2. 再做 `SafBackend` 的**只读路径**（list/stat/read），能覆盖“浏览 + 下载”这一大半使用场景。
3. 最后补写路径与语义降级，并保留“写操作失败时回退到路径模式”的开关。

## 7. 不建议现在做的理由

当前实现刚刚跑通协议链路（NEGOTIATE → SESSION_SETUP → TREE_CONNECT → CREATE/READ/WRITE/QUERY_DIRECTORY/CLOSE 全绿），**协议层稳定性优先于存储层抽象**。SAF 的收益（Android/data、OTG、Play 政策）在当前“局域网自用”场景里优先级不高，且改造会引入随机写降级这个用户可感知的性能回退。建议等协议层补齐（签名/加密、QUERY_INFO 细节、断线重连）之后再启动。
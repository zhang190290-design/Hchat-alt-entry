# 变更记录

本文件记录每次正式发布的改动。技术细节与锚点依据见 `docs/WECHAT_APIS.md`。

## 6.6.8（2026-11-29）

适配目标：微信 8.0.80（versionCode 3220），arm64-v8a，libxposed API 102。

### 新增：安全消息（发送侧）

- 设置 → 实用 → 增强 → 安全消息，或聊天里发 `#安全` 切换开关，两处读写同一配置键。
- 开启后发出的文本消息在 msgsource 携带 `<sec_msg_node>`（`clip-len=0`、`bubble-type=2`、`sfn=1`），
  接收方长按不显示复制、选择、转发等菜单项。
- 发送实现：`WeChatMessageApi.sendTextWithMsgSource(talker, text, nodeXml)`，
  走 `NetSceneSendMsg` 的 `flag | 1` + `HashMap{sec_msg_node -> 内部字段}` 合并路径。
  8.0.80 的文本请求构造器是五参，没有 `String msgSource` 尾参（六参路径会抛「无语义匹配的文本请求构造器」）。
- 发送失败不拦截，自动退回微信普通文本发送，避免丢消息。

### 新增：反安全消息（接收侧）

- 设置 → 实用 → 增强 → 反安全消息，或聊天里发 `#反安全消息` 切换开关。
- hook 消息基类 `lm.d8.parseBuff()`，解析完成后把 msgsource 里的 `<sec_msg_node>` 剥掉并写回字段 `G`，
  本机长按恢复复制、选择、转发。
- 只影响开关生效后新收到/新解析的消息，历史消息不追溯。

### 新增：隐蔽@全体（`#艾特`）

- 群聊里发 `#艾特`：指令本身不发送，只登记待注入状态（60 秒窗口）。
- 下一条消息（文本 / 图片 / 表情 / 语音等任意类型）入库时注入 `<atuserlist>`，
  服务端按真实 wxid 逐个推「有人@我」，正文里不出现 @ 文本，也不受「仅群主可@全体」限制。
- 只生效一条：注入后立即清空标记。
- 注入前校验 `field_isSend == 1` 与 `field_talker`，避免误改接收消息或串会话。
- 定位方式：入库方法锚点日志串 `Error insert message msg:%s talker:%s`（8.0.80 为三参，命中 `storage.g9#a`）；
  节点合并优先反射调用 `mergeMsgSourceNode`（锚点正则字面量 `(?s)<alnode[^>]*>.*?</alnode>`），失败回退改 `lm.d8.G`。
- 单次最多 200 人（微信服务端上限），排除自己、`weixin`、`filehelper`。

### 构建与发布

- 正式版 versionName 基线 `6.6.6`、versionCode 基线 `1030`，保证能覆盖已安装的 1026。
- 新增 `.github/workflows/build-custom.yml`：按指定版本名/版本号出包，只上传 artifact，不建 Release。
- 已知：小程序进程的「虚拟定位」hook 在本机 appbrand0/1 返回 false，与本版改动无关。

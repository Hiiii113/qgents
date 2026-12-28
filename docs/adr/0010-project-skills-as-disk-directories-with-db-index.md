# Skill 以磁盘目录为文件真源，数据库仅存元数据索引与显式注册

我们将项目 **Skill** 从数据库单字段 `content` 迁移为项目持久目录下的目录包：每个 Skill 对应 `data/projects/<projectId>/skills/<directory_name>/` 下的一整个目录（含入口 `SKILL.md` 及可选附属文档、脚本），MySQL `skills` 表只保留元数据索引（`directory_name`、`name`、`description`、`status` 等）。只有通过上传导入或 **Agent** 显式调用 `save_skill` 工具才会向平台注册或更新元数据；**运行**启动前只查数据库构造按 ID 升序排列的 `<skills>` 目录，运行循环内系统提示词冻结不变，保护前缀缓存。

在读写通道上，现有 `read_file / write_file / edit_file / find_files / grep_search` 扩展识别 `/qgents/skills/...` 路径并在后端进程内直接访问项目 Skill 目录（免工作区、免容器），Docker 沙箱同步挂载同一路径 `/qgents/skills`（`rw`），使 Agent 读文档、写多文件 Skill 与运行附属脚本复用同一套路径与工具，无需维护平行文件工具集。Skill 对项目内全体成员开放（上传、查看、启停、删除），所有会话与子 Agent 均可使用 Skill 工具；前端不再提供在线文本编辑，改为支持 `SKILL.md` 单文件与 `.zip` 递归批量导入（按单个 Skill 逐项校验并返回成功/失败清单）、多文件只读预览与精准删目录。

## Considered Options

- **每次运行前递归扫描 `skills/` 目录自动发现**：会绕开 `ACTIVE / DISABLED` 状态管理与实时列表，且未写完的半成品目录会被误注入下一次运行，也不利于保持按 ID 稳定排序的提示词前缀。
- **沙箱只读挂载 + 新增 `read_skill_file / write_skill_file` 专用工具**：虽然隔离了误改风险，但复制了一整套与编码工具重叠的文件接口，也割裂了 AI 在沙箱中编写并就地测试脚本的自然工作流。
- **按 `<skillId>` 命名磁盘目录或限制仅管理员维护**：数字目录名不利于人和 Agent 定位脚本，管理员独占则提高了小团队沉淀 Skill 的门槛；改为保留中文可读目录名（冲突追加 `-2`）并由数据库 `directory_name` 1:1 绑定，兼顾可读性与删除精准性。

## Consequences

- `skills` 表移除 `content` 列，新增 `directory_name`（与 `name` 均在项目内唯一），删除 Skill 时按 `directory_name` 在项目级锁内原子删除记录与对应磁盘目录。
- 压缩包导入递归扫描目录，遇到含 `SKILL.md` 的目录即停止继续下钻；压缩包本身需通过路径穿越、符号链接与总大小/文件数安全校验，单包内各 Skill 独立校验并汇总返回成功与失败明细。
- 沙箱容器对 `/qgents/skills` 拥有读写权限，停用 Skill 的目录在容器内物理上仍可见，但在未注册或停用状态下不会注入 `<skills>` 目录；评测运行器准备 Skill 时同步落盘到临时项目目录。

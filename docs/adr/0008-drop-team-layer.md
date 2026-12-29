# 移除 Team 层，由 Project 作为顶级协作边界

GitHub App 安装授权现已改为绑定用户。仓库导入仍由项目管理员在项目内管理。

我们决定移除系统中的 Team（团队）层级，由 **Project（项目）**直接作为唯一的顶级协作与权限边界。用户登录后直接访问并创建所属项目；项目成员由项目管理员直接按邮箱添加；原本挂在 Team 下的 GitHub App 安装关系随之迁移到 Project 级。

## Considered Options

- **保留 Team → Project 两级层级**：对当前协作场景增加了建团队、选团队、邀请进团队再拉进项目的多余路径，前后端都要维护两套成员与权限模型。

## Consequences

- `team/` 包、Team 相关表与 `/me/current-team` 被移除。
- 项目创建/列表与 GitHub App 安装接口改为直接归属 Project。
- 认证接口同步移除前端 RSA 公钥加密要求，直接走标准 HTTPS 明文密码传输。

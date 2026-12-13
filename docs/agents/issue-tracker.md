# Issue tracker: GitHub

Issue 与 spec 存为本仓库的 GitHub issue（`Hiiii113/qgents`），统一用 `gh`。

## 操作

- **建**：`gh issue create --title "..." --body "..."`，多行正文用 heredoc。
- **读**：`gh issue view <n> --json number,title,body,labels,comments`。
- **列**：`gh issue list --state open --json number,title,labels`，需要时加 `--label`。
- **评论**：`gh issue comment <n> --body "..."`。
- **标签**：`gh issue edit <n> --add-label "..."` / `--remove-label "..."`。
- **关闭**：先 `gh issue comment <n> --body "..."` 说明原因，再 `gh issue close <n>`；对已关闭的 issue 用 `close --comment` 会丢掉评论但仍返回 0。

`gh` 在克隆目录内自动推断仓库，不确定时用 `gh repo view --json nameWithOwner` 确认。只投到 `Hiiii113/qgents`，不要投到 skill 来源仓库 `mattpocock/skills`。

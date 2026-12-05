---
{
  "schema": "enchron.regression.promises",
  "schemaVersion": 1,
  "feature": "media-import",
  "title": "Media Import",
  "promises": [
    {
      "id": "promise:media-import:c01",
      "title": "通过系统文件选择器导入。这是真实用户的主路径，文件与目录分别由系统选择器返回。",
      "statement": "通过系统文件选择器多选文件导入，每个文件成为一条库引用；通过系统目录选择器导入目录，所选目录在库内镜像为库文件夹，其可播放文件成为库引用，源文件不被修改。",
      "automation": {
        "scope": "included"
      }
    },
    {
      "id": "promise:media-import:c03",
      "title": "验证用的注入路径：位于 TestMediaInbox 内的文件经由通道命令 `importMedia` 导入，走的是同一个 addFiles 入口。",
      "statement": "验证用的注入路径：位于 TestMediaInbox 内的文件经由通道命令 `importMedia` 导入，走的是同一个 addFiles 入口。",
      "automation": {
        "scope": "included"
      }
    }
  ]
}
---
# Media Import promises

Every commitment in this feature is included in unattended Regression Catalog v1 coverage.

## Source traceability

### `promise:media-import:c01`

Proposal `PR-MI-C01` comes from `.agents/skills/vp-e2e/features/media-import.md` at line 7, section Sub-features, source ordinal 1.

The Promise covers only the commitment stated in front matter. Scenario evidence for another commitment cannot substitute for it.


### `promise:media-import:c03`

Proposal `PR-MI-C03` comes from `.agents/skills/vp-e2e/features/media-import.md` at line 9, section Sub-features, source ordinal 3.

The Promise covers only the commitment stated in front matter. Scenario evidence for another commitment cannot substitute for it.

package app.dotshermes.ui.chat

import app.dotshermes.R

// Ported from T3 Code d769c2a, packages/shared/src/{markdownFileIcon,video}.ts.
// MIT, Copyright (c) 2026 T3 Tools Inc. See assets/file-artwork-notices.txt.
// Preserve exact names and prefer compound suffixes. No path is opened by this lookup.
private val positionSuffix = Regex(""":[0-9]+(?::[0-9]+)?$""")

internal fun t3FileIcon(name: String): Int? {
    val base = name.substringAfterLast('/').substringAfterLast('\\').replace(positionSuffix, "").lowercase()
    if (base.startsWith("tsconfig.") && base.endsWith(".json")) return R.drawable.pierre_typescript
    when (base) {
        "agents.md" -> return R.drawable.pierre_agents
        ".babelrc", ".babelrc.json", "babel.config.js", "babel.config.cjs",
        "babel.config.json", "babel.config.mjs" -> return R.drawable.pierre_babel
        ".bash_profile", ".bashrc", ".zprofile", ".zshenv", ".zshrc" -> return R.drawable.pierre_bash
        "biome.json", "biome.jsonc" -> return R.drawable.pierre_biome
        ".browserslistrc" -> return R.drawable.pierre_browserslist
        "bun.lock", "bun.lockb", "bunfig.toml" -> return R.drawable.pierre_bun
        "claude.md" -> return R.drawable.pierre_claude
        ".dockerignore", "compose.yaml", "compose.yml", "docker-compose.yaml",
        "docker-compose.yml", "docker-compose.override.yml", "dockerfile" -> return R.drawable.pierre_docker
        "mix.lock" -> return R.drawable.pierre_elixir
        ".eslintignore", ".eslintrc", ".eslintrc.cjs", ".eslintrc.js", ".eslintrc.json",
        ".eslintrc.yaml", ".eslintrc.yml", "eslint.config.js", "eslint.config.cjs",
        "eslint.config.mjs", "eslint.config.mts", "eslint.config.ts" -> return R.drawable.pierre_eslint
        ".gitattributes", ".gitignore", ".gitkeep", ".gitmodules" -> return R.drawable.pierre_git
        "readme.md" -> return R.drawable.pierre_markdown
        "next.config.js", "next.config.mjs", "next.config.mts", "next.config.ts" -> return R.drawable.pierre_nextjs
        "package.json" -> return R.drawable.pierre_npm
        ".oxlintrc.json", ".oxlintrc.jsonc", "oxlint.config.ts", "oxlint.config.mts",
        ".oxfmtrc.json", ".oxfmtrc.jsonc", "oxfmt.config.ts", "oxfmt.config.mts" -> return R.drawable.pierre_oxc
        "pnpm-lock.yaml", "pnpm-workspace.yaml", "pnpm-lock.yml", "pnpm-workspace.yml",
        "pnpmfile.js", "pnpmfile.cjs" -> return R.drawable.pierre_pnpm
        ".postcssrc", ".postcssrc.json", ".postcssrc.yaml", ".postcssrc.yml",
        "postcss.config.js", "postcss.config.cjs", "postcss.config.mjs", "postcss.config.ts" -> return R.drawable.pierre_postcss
        ".prettierignore", ".prettierrc", ".prettierrc.json", ".prettierrc.cjs",
        ".prettierrc.js", ".prettierrc.mjs", ".prettierrc.toml", ".prettierrc.yaml",
        ".prettierrc.yml", "prettier.config.js", "prettier.config.cjs", "prettier.config.mjs" -> return R.drawable.pierre_prettier
        "rolldown.config.js", "rolldown.config.ts", "rolldown.config.mjs",
        "rolldown.config.mts", "rolldown.config.cjs", "rolldown.config.cts" -> return R.drawable.pierre_rolldown
        "gemfile", "rakefile" -> return R.drawable.pierre_ruby
        ".stylelintignore", ".stylelintrc", ".stylelintrc.cjs", ".stylelintrc.js",
        ".stylelintrc.json", ".stylelintrc.mjs", ".stylelintrc.yaml", ".stylelintrc.yml",
        "stylelint.config.js", "stylelint.config.cjs", "stylelint.config.mjs" -> return R.drawable.pierre_stylelint
        "svgo.config.js", "svgo.config.cjs", "svgo.config.mjs", "svgo.config.ts" -> return R.drawable.pierre_svgo
        "tailwind.config.js", "tailwind.config.cjs", "tailwind.config.mjs",
        "tailwind.config.ts" -> return R.drawable.pierre_tailwind
        ".terraform.lock.hcl" -> return R.drawable.pierre_terraform
        "tsconfig.json" -> return R.drawable.pierre_typescript
        "vite.config.js", "vite.config.mjs", "vite.config.mts", "vite.config.ts" -> return R.drawable.pierre_vite
        "vitest.config.js", "vitest.config.ts", "vitest.config.mjs", "vitest.config.mts",
        "vitest.config.cjs", "vitest.config.cts", "vitest.workspace.js", "vitest.workspace.ts",
        "vitest.workspace.mjs", "vitest.workspace.mts" -> return R.drawable.pierre_vitest
        "webpack.config.js", "webpack.config.babel.js", "webpack.config.cjs",
        "webpack.config.mjs", "webpack.config.ts" -> return R.drawable.pierre_webpack
    }
    val dot = base.lastIndexOf('.')
    if (dot < 0) return null
    val prev = base.lastIndexOf('.', dot - 1)
    if (prev >= 0) byExtension(base.substring(prev + 1))?.let { return it }
    return byExtension(base.substring(dot + 1))
}

private fun byExtension(extension: String): Int? =
    when (extension) {
        "astro" -> R.drawable.pierre_astro
        "bash", "fish", "sh", "zsh" -> R.drawable.pierre_bash
        "c", "h" -> R.drawable.pierre_c
        "cc", "cpp", "cxx", "hh", "hpp", "hxx", "inl" -> R.drawable.pierre_cpp
        "cs", "csx" -> R.drawable.pierre_csharp
        "css", "less", "postcss" -> R.drawable.pierre_css
        "db", "sql", "sqlite", "sqlite3" -> R.drawable.pierre_database
        "ex", "exs" -> R.drawable.pierre_elixir
        "eot", "woff", "woff2" -> R.drawable.pierre_font
        "go" -> R.drawable.pierre_go
        "gql", "graphql" -> R.drawable.pierre_graphql
        "htm", "html" -> R.drawable.pierre_html
        "avif", "bmp", "gif", "ico", "icns", "jpeg", "jpg", "png", "webp" -> R.drawable.pierre_image
        "cjs", "js", "mjs" -> R.drawable.pierre_javascript
        "test.js", "spec.js", "test.jsx", "spec.jsx" -> R.drawable.pierre_javascript_test
        "json", "jsonc" -> R.drawable.pierre_json
        "kt", "kts" -> R.drawable.pierre_kotlin
        "md", "mdx", "mdx.tsx" -> R.drawable.pierre_markdown
        "m", "mm" -> R.drawable.pierre_objc
        "py", "pyi", "pyw", "pyx" -> R.drawable.pierre_python
        "jsx", "tsx" -> R.drawable.pierre_react
        "erb", "rake", "rb" -> R.drawable.pierre_ruby
        "rs" -> R.drawable.pierre_rust
        "sass", "scss" -> R.drawable.pierre_sass
        "svelte" -> R.drawable.pierre_svelte
        "svg" -> R.drawable.pierre_svg
        "swift" -> R.drawable.pierre_swift
        "csv", "tsv" -> R.drawable.pierre_table
        "tf", "tfstate", "tfvars" -> R.drawable.pierre_terraform
        "env", "env.development", "env.local", "env.production", "ini", "txt" -> R.drawable.pierre_text
        "cts", "mts", "ts" -> R.drawable.pierre_typescript
        "test.ts", "spec.ts", "test.tsx", "spec.tsx" -> R.drawable.pierre_typescript_test
        "avi", "m2t", "m2ts", "m4v", "mkv", "mov", "mp4", "ogv", "webm" -> R.drawable.pierre_video
        "code-workspace" -> R.drawable.pierre_vscode
        "vue" -> R.drawable.pierre_vue
        "wasm" -> R.drawable.pierre_wasm
        "yml", "yaml" -> R.drawable.pierre_yml
        "zig" -> R.drawable.pierre_zig
        "7z", "bz2", "gz", "jar", "rar", "tar", "tgz", "zip" -> R.drawable.pierre_zip
        else -> null
    }

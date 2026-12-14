package com.nextfile.manager.util

/**
 * Display names for file formats, used by the format list of the 代码 (and
 * 电子书) category.
 *
 * These are proper nouns — Kotlin, Java, JSON, YAML … read the same in every
 * locale — so they live here instead of in strings.xml: a translatable copy in
 * seven languages would only add drift, not value. Anything unknown falls back
 * to the upper-cased extension (EPUB, PDF, MOBI).
 */
object CodeLang {

    private val names = mapOf(
        // JVM / Android
        "kt" to "Kotlin", "kts" to "Kotlin", "java" to "Java", "gradle" to "Gradle",
        "groovy" to "Groovy", "scala" to "Scala", "sc" to "Scala",
        "clj" to "Clojure", "cljs" to "ClojureScript",
        // scripts & shells
        "py" to "Python", "pyw" to "Python", "rb" to "Ruby", "php" to "PHP",
        "pl" to "Perl", "pm" to "Perl", "lua" to "Lua",
        "sh" to "Shell", "bash" to "Shell", "zsh" to "Shell", "fish" to "Shell",
        "bat" to "Batch", "cmd" to "Batch", "ps1" to "PowerShell",
        // web
        "js" to "JavaScript", "mjs" to "JavaScript", "cjs" to "JavaScript",
        "jsx" to "React JSX", "tsx" to "React TSX", "vue" to "Vue",
        "svelte" to "Svelte", "css" to "CSS", "scss" to "SCSS", "sass" to "Sass",
        "less" to "Less", "html" to "HTML", "htm" to "HTML", "xhtml" to "HTML",
        "asp" to "ASP", "jsp" to "JSP", "ejs" to "EJS", "erb" to "ERB",
        // systems languages
        "c" to "C", "h" to "C Header", "cc" to "C++", "cpp" to "C++",
        "cxx" to "C++", "hpp" to "C++ Header", "hh" to "C++ Header",
        "cs" to "C#", "go" to "Go", "rs" to "Rust", "swift" to "Swift",
        "m" to "Objective-C", "mm" to "Objective-C++", "dart" to "Dart",
        "zig" to "Zig", "nim" to "Nim", "asm" to "Assembly", "s" to "Assembly",
        "v" to "Verilog", "sv" to "SystemVerilog", "vhd" to "VHDL", "vhdl" to "VHDL",
        // data / config / markup
        "json" to "JSON", "jsonc" to "JSONC", "xml" to "XML", "yml" to "YAML",
        "yaml" to "YAML", "toml" to "TOML", "ini" to "INI", "cfg" to "Config",
        "conf" to "Config", "properties" to "Properties", "mk" to "Makefile",
        "cmake" to "CMake", "proto" to "Protobuf", "graphql" to "GraphQL",
        "gql" to "GraphQL", "tf" to "Terraform", "hcl" to "HCL",
        // query / docs-as-code / misc
        "sql" to "SQL", "tex" to "TeX", "bib" to "BibTeX", "ipynb" to "Jupyter",
        "hs" to "Haskell", "ex" to "Elixir", "exs" to "Elixir", "erl" to "Erlang",
        "hrl" to "Erlang", "jl" to "Julia", "rkt" to "Racket", "r" to "R",
    )

    /** "Kotlin" for `kt`, "KT" for anything unknown, "EPUB" for `epub`. */
    fun displayName(ext: String): String =
        names[ext.lowercase()] ?: ext.uppercase()
}

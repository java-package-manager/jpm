---
"jpm": minor
---

Extensions can declare a language server (`"lsp"` in their manifest) with the files it is for and what it does: diagnostics, formatting, range formatting or code actions. `jpm lsp` starts it when such a file is opened and passes its results on to the editor.

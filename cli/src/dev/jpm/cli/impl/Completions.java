package dev.jpm.cli.impl;

import java.util.List;

final class Completions {
    private Completions() {
    }

    static final List<String> SHELLS = List.of("bash", "zsh", "fish", "powershell");

    static String script(String shell) {
        return switch (shell) {
            case "bash" -> BASH;
            case "zsh" -> ZSH;
            case "fish" -> FISH;
            case "powershell" -> POWERSHELL;
            default -> throw new IllegalArgumentException(shell);
        };
    }

    private static final String BASH = """
            # jpm completions for bash: `source <(jpm completions bash)`
            # Each Tab asks `jpm __complete <program> <count> <words...> <current>`, which answers one candidate a line,
            # a tab before its description, and `:files` when file names fit too.
            _jpm() {
                local cur words cword
                if declare -F _get_comp_words_by_ref >/dev/null 2>&1; then
                    _get_comp_words_by_ref -n : cur words cword
                else
                    cur="${COMP_WORDS[COMP_CWORD]}"
                    words=("${COMP_WORDS[@]}")
                    cword=$COMP_CWORD
                fi
                local IFS=$'\\n' line files=0
                local -a out
                out=($("${words[0]}" __complete "${words[0]##*/}" "$((cword - 1))" "${words[@]:1:cword-1}" "$cur" 2>/dev/null))
                COMPREPLY=()
                for line in "${out[@]}"; do
                    if [ "$line" = ":files" ]; then files=1; else COMPREPLY+=("${line%%$'\\t'*}"); fi
                done
                if [ "$files" = 1 ]; then COMPREPLY+=($(compgen -f -- "$cur")); fi
                if declare -F __ltrim_colon_completions >/dev/null 2>&1; then __ltrim_colon_completions "$cur"; fi
            }
            complete -o default -F _jpm jpm jvm jpmx
            """;

    private static final String ZSH = """
            #compdef jpm jvm jpmx
            # jpm completions for zsh: `source <(jpm completions zsh)`, or save as _jpm in your $fpath
            # Each Tab asks `jpm __complete <program> <count> <words...> <current>`, which answers one candidate a line,
            # a tab before its description, and `:files` when file names fit too.
            _jpm() {
                local -a out pairs
                local line value description files=0
                out=("${(@f)$(${words[1]} __complete ${words[1]:t} $((CURRENT - 2)) "${(@)words[2,CURRENT-1]}" "${words[CURRENT]}" 2>/dev/null)}")
                for line in $out; do
                    [[ -z $line ]] && continue
                    if [[ $line == :files ]]; then files=1; continue; fi
                    value=${line%%$'\\t'*}
                    description=
                    [[ $line == *$'\\t'* ]] && description=${line#*$'\\t'}
                    pairs+=("${value//:/\\\\:}${description:+:$description}")
                done
                (( ${#pairs} )) && _describe 'value' pairs
                (( files )) && _files
                return 0
            }
            if [ "$funcstack[1]" = _jpm ]; then
                _jpm "$@"
            else
                compdef _jpm jpm jvm jpmx
            fi
            """;

    private static final String FISH = """
            # jpm completions for fish: `jpm completions fish | tee ~/.config/fish/completions/{jpm,jvm,jpmx}.fish >/dev/null`
            # (fish loads a command's completions from the file of its name, so jvm and jpmx need copies of their own)
            # Each Tab asks `jpm __complete <program> <count> <words...> <current>`, which answers one candidate a line,
            # a tab before its description, and `:files` when file names fit too.
            function __jpm_complete
                set -l tokens (commandline -opc)
                set -l exe $tokens[1]
                set -e tokens[1]
                for line in ($exe __complete (basename $exe) (count $tokens) $tokens (commandline -ct) 2>/dev/null)
                    if test "$line" = ":files"
                        __fish_complete_path (commandline -ct)
                    else
                        echo $line
                    end
                end
            end
            complete -c jpm -e
            complete -c jvm -e
            complete -c jpmx -e
            complete -c jpm -f -a '(__jpm_complete)'
            complete -c jvm -f -a '(__jpm_complete)'
            complete -c jpmx -f -a '(__jpm_complete)'
            """;

    private static final String POWERSHELL = """
            # jpm completions for PowerShell: `jpm completions powershell | Out-String | Invoke-Expression`
            # Each Tab asks `jpm __complete <program> <count> <words...> <current>`, which answers one candidate a line,
            # a tab before its description, and `:files` when file names fit too.
            Register-ArgumentCompleter -Native -CommandName jpm, jvm, jpmx -ScriptBlock {
                param($wordToComplete, $commandAst, $cursorPosition)
                $words = @($commandAst.CommandElements | Where-Object { $_.Extent.EndOffset -lt $cursorPosition } | ForEach-Object { $_.ToString() })
                $exe = $words[0]
                $rest = @(if ($words.Count -gt 1) { $words[1..($words.Count - 1)] })
                $program = [System.IO.Path]::GetFileNameWithoutExtension($exe)
                & $exe __complete $program $rest.Count @rest $wordToComplete 2>$null | ForEach-Object {
                    if ($_ -eq ':files') { return }
                    $value, $description = $_ -split "`t", 2
                    if (-not $description) { $description = $value }
                    [System.Management.Automation.CompletionResult]::new($value, $value, 'ParameterValue', $description)
                }
            }
            """;
}

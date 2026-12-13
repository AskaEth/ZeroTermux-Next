# zt.sh — helpers for plugin scripts (doc/plugins.md, "Script helpers").
# Bound into every environment at $ZT_PLUGIN_LIB; source it once per script:
#   . "$ZT_PLUGIN_LIB"
# POSIX sh and busybox applets only: no jq, python or bashisms.

# Literal control characters the case patterns below match. Command substitution
# strips trailing newlines, so the newline stays a quoted literal and the rest
# come from printf (none of them is a newline).
_zt_nl='
'
_zt_tab=$(printf '\t')
_zt_cr=$(printf '\r')
_zt_bs=$(printf '\b')
_zt_ff=$(printf '\f')
# A literal backslash for the case pattern below. Quoting it inline is not
# portable: some shells read '\\' as two backslashes, others as an escaped
# one, so the match goes through a variable instead.
_zt_bk='\'

# Prints $1 as a JSON string literal, quotes included: escapes '"', '\', the
# named control characters and every other C0 control or DEL as \uXXXX, and
# leaves everything else — printable ASCII and UTF-8 text included — untouched.
zt_json_string() {
    _zt_in=$1
    _zt_out='"'
    while [ -n "$_zt_in" ]; do
        _zt_c=${_zt_in%"${_zt_in#?}"}
        _zt_in=${_zt_in#?}
        case "$_zt_c" in
            '"') _zt_out="$_zt_out\\\"" ;;
            "$_zt_bk") _zt_out="$_zt_out\\\\" ;;
            "$_zt_nl") _zt_out="$_zt_out\\n" ;;
            "$_zt_tab") _zt_out="$_zt_out\\t" ;;
            "$_zt_cr") _zt_out="$_zt_out\\r" ;;
            "$_zt_bs") _zt_out="$_zt_out\\b" ;;
            "$_zt_ff") _zt_out="$_zt_out\\f" ;;
            [[:cntrl:]])
                # printf's "'x" idiom gives the byte's numeric value (POSIX).
                _zt_v=$(printf '%d' "'$_zt_c")
                _zt_out="$_zt_out\\u$(printf '%04x' "$_zt_v")" ;;
            *) _zt_out="$_zt_out$_zt_c" ;;
        esac
    done
    _zt_out="$_zt_out\""
    printf '%s' "$_zt_out"
}

# Emits {"progress":<0..1|null>} as one event line; anything else returns 1
# without output so a bad value cannot corrupt the response stream.
zt_progress() {
    case $1 in
        null) printf '{"progress":null}\n' ;;
        # Rejects anything but a JSON number in 0..1: stray characters, empty
        # or dot-only text, doubled/edge dots, leading zeros, an integer part
        # above 1 and a fraction above 0 on a leading 1.
        ''|*[!0-9.]*|*.*.*|[.]*|*.|0[0-9]*|[2-9]*|[0-9][0-9]*|1.*[1-9]*) return 1 ;;
        *) printf '{"progress":%s}\n' "$1" ;;
    esac
}

# Emits {"status":"<text>"} — a progress event carrying a short status line.
zt_status() { printf '{"status":%s}\n' "$(zt_json_string "$1")"; }

# Emits the final {"ok":true} response, with "message" when one is given.
zt_ok() {
    if [ $# -eq 0 ]; then
        printf '{"ok":true}\n'
    else
        printf '{"ok":true,"message":%s}\n' "$(zt_json_string "$1")"
    fi
}

# Emits the final {"ok":false,"error":"<text>"} response.
zt_fail() { printf '{"ok":false,"error":%s}\n' "$(zt_json_string "$1")"; }

# Emits {"ok":true,"text":"<text>"} — the info response.
zt_text() { printf '{"ok":true,"text":%s}\n' "$(zt_json_string "$1")"; }

# Emits {"open":"<uri>"} — an event line asking the app to open a URI.
zt_open() { printf '{"open":%s}\n' "$(zt_json_string "$1")"; }

# Prints the text of the first locale=<text> argument whose locale is $ZT_LOCALE,
# then its language part, then "en". Prints nothing and returns 1 when none
# matches; the text may contain '=' and spaces, the locale may not.
zt_pick() {
    _zt_want_lang=${ZT_LOCALE%%-*}
    for _zt_want in "$ZT_LOCALE" "$_zt_want_lang" "en"; do
        [ -n "$_zt_want" ] || continue
        for _zt_arg in "$@"; do
            case $_zt_arg in
                "$_zt_want"=*) printf '%s' "${_zt_arg#*=}"; return 0 ;;
            esac
        done
    done
    return 1
}

# The helpers below build the protocol-2 extension fields. Rule for arguments:
# a member that is always a string takes plain text (escaped here), one that is
# always a number takes digits, and one that is JSON — an object, an array or a
# string — takes raw JSON text the script already produced, for example with
# zt_json_string or a literal. The helpers check the member's shape, never the
# JSON text's validity: broken JSON makes the whole response invalid.

# Prints the "apply" object a response or ui update carries to request terminal
# changes; only the parts given appear. colorScheme and extraKeys take the
# data-file JSON text, fontSize an integer in the app's 8..28 range.
#   zt_apply colorScheme='<json>' extraKeys='<json>' fontSize=16
zt_apply() {
    _zt_m=''
    for _zt_arg in "$@"; do
        case $_zt_arg in
            colorScheme=*)
                _zt_v=${_zt_arg#*=}
                [ -n "$_zt_v" ] || return 1
                _zt_m="$_zt_m,\"colorScheme\":$_zt_v" ;;
            extraKeys=*)
                _zt_v=${_zt_arg#*=}
                [ -n "$_zt_v" ] || return 1
                _zt_m="$_zt_m,\"extraKeys\":$_zt_v" ;;
            fontSize=*)
                _zt_v=${_zt_arg#*=}
                case $_zt_v in ''|*[!0-9]*) return 1 ;; esac
                [ "$_zt_v" -ge 8 ] && [ "$_zt_v" -le 28 ] || return 1
                _zt_m="$_zt_m,\"fontSize\":$_zt_v" ;;
            *) return 1 ;;
        esac
    done
    printf '{%s}\n' "${_zt_m#,}"
}

# Prints the "environment" object a response or ui update carries to request a
# change to the environment the script ran in; only the parts given appear and
# profile and newProfile never go together. name, profile and loginShell take
# plain text, newProfile the profile spec as raw JSON (the profile store's
# shape: sharedStorage, binds, dns, fakeRoot, isolate, memoryLimitMb,
# cpuLimitPercent, hostname, readOnlyRoot).
#   zt_environment name='New name' profile='profile-id' loginShell='/bin/bash'
#   zt_environment newProfile='{"isolate":true,"memoryLimitMb":2048}'
zt_environment() {
    _zt_m=''
    _zt_has_profile=0
    _zt_has_new=0
    for _zt_arg in "$@"; do
        case $_zt_arg in
            name=*)
                _zt_m="$_zt_m,\"name\":$(zt_json_string "${_zt_arg#*=}")" ;;
            profile=*)
                _zt_has_profile=1
                _zt_m="$_zt_m,\"profile\":$(zt_json_string "${_zt_arg#*=}")" ;;
            newProfile=*)
                _zt_v=${_zt_arg#*=}
                [ -n "$_zt_v" ] || return 1
                _zt_has_new=1
                _zt_m="$_zt_m,\"newProfile\":$_zt_v" ;;
            loginShell=*)
                _zt_m="$_zt_m,\"loginShell\":$(zt_json_string "${_zt_arg#*=}")" ;;
            *) return 1 ;;
        esac
    done
    # The protocol refuses profile and newProfile together; do not emit it.
    [ "$_zt_has_profile" -eq 0 ] || [ "$_zt_has_new" -eq 0 ] || return 1
    printf '{%s}\n' "${_zt_m#,}"
}

# Emits {"ui":{...}} — a page-update event line a resident ui.load/ui.event
# script prints while its page stays open; the page closes it by ending the
# process. Members: values and apply and environment take raw JSON, page and
# message take plain text, close takes nothing (true) or =true/=false.
#   zt_ui_update values='{"title":"Hi"}' message='done'
zt_ui_update() {
    _zt_m=''
    for _zt_arg in "$@"; do
        case $_zt_arg in
            values=*)
                _zt_v=${_zt_arg#*=}
                [ -n "$_zt_v" ] || return 1
                _zt_m="$_zt_m,\"values\":$_zt_v" ;;
            page=*)
                _zt_m="$_zt_m,\"page\":$(zt_json_string "${_zt_arg#*=}")" ;;
            close)
                _zt_m="$_zt_m,\"close\":true" ;;
            close=true|close=false)
                _zt_m="$_zt_m,\"close\":${_zt_arg#*=}" ;;
            message=*)
                _zt_m="$_zt_m,\"message\":$(zt_json_string "${_zt_arg#*=}")" ;;
            apply=*)
                _zt_v=${_zt_arg#*=}
                [ -n "$_zt_v" ] || return 1
                _zt_m="$_zt_m,\"apply\":$_zt_v" ;;
            environment=*)
                _zt_v=${_zt_arg#*=}
                [ -n "$_zt_v" ] || return 1
                _zt_m="$_zt_m,\"environment\":$_zt_v" ;;
            *) return 1 ;;
        esac
    done
    printf '{"ui":{%s}}\n' "${_zt_m#,}"
}

# Emits the final {"ok":true,<members>} response; <members> is the response's
# extra fields as raw JSON object content, like '"values":{...},"apply":{...}'.
# It covers the ui.load/ui.event answers and any ok response the dedicated
# helpers do not. An empty or missing argument emits a plain {"ok":true}.
zt_ok_ex() {
    if [ $# -eq 0 ] || [ -z "$1" ]; then
        printf '{"ok":true}\n'
    else
        printf '{"ok":true,%s}\n' "$1"
    fi
}

# Emits the final {"ok":false,<members>} response; <members> is raw JSON object
# content, normally starting with '"error":'. Same shape rule as zt_ok_ex.
zt_fail_ex() {
    if [ $# -eq 0 ] || [ -z "$1" ]; then
        printf '{"ok":false}\n'
    else
        printf '{"ok":false,%s}\n' "$1"
    fi
}

# Emits {"ok":true,"data":<json>} — the data.load answer; $1 is the generated
# data file's content as raw JSON (an object or an array).
zt_data() { printf '{"ok":true,"data":%s}\n' "$1"; }

# Emits {"ok":true,"content":<json>} — the mcp.call answer; $1 is the tool
# result as raw JSON: a JSON string for text, an object or array for structure.
zt_content() { printf '{"ok":true,"content":%s}\n' "$1"; }

# Emits {"ok":true,"checked":<bool>} — the info answer for a toggle menu item;
# the argument is the switch's current state.
zt_checked() {
    case $1 in
        true|false) printf '{"ok":true,"checked":%s}\n' "$1" ;;
        *) return 1 ;;
    esac
}

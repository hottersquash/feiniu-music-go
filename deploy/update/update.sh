#!/usr/bin/env bash
set -euo pipefail
umask 077
cd -- "$(dirname -- "$0")"
export PATH="$PWD/bin:$PATH"
mkdir -p cache logs
mkdir -p -m 755 public public/apk
chmod 755 public public/apk
tmp=$(mktemp -d cache/run.XXXXXXXX)
trap 'rm -rf -- "$tmp"' EXIT
exec 8>cache/publish.lock
exec 9>cache/refresh.lock

fail() { echo "$*" >&2; exit 1; }
valid_config() {
    jq -e '
      (.repository | test("^[a-zA-Z0-9_-]+/[a-zA-Z0-9_.-]+$")) and
      (.origin | test("^https://[A-Za-z0-9.-]+$")) and
      (.enabled | type == "boolean") and (.blockedVersions | type == "array") and
      all(.blockedVersions[]; type == "number" and . == floor and . > 0 and . <= 2100000000)
    ' "$1" >/dev/null
}
valid_config config.json || fail 'Invalid config.json'
repo=$(jq -r .repository config.json)
origin=$(jq -r .origin config.json)
prefix="$origin/updates/feiniu-music-go"

# Lock 8 covers local policy and publication only. No network I/O under this lock.
publish() {
    local now file active='' saved='{"lastSuccessAt":0,"candidates":[]}'
    now=$(date +%s)
    if [[ -f cache/state.json ]]; then saved=$(cat cache/state.json); fi
    jq -n --slurpfile cfg config.json --argjson saved "$saved" --arg repo "$repo" \
        --arg prefix "$prefix" --argjson now "$now" '
        $cfg[0] as $c
        | (if $saved.repository == $repo then $saved.lastSuccessAt else 0 end) as $at
        | {enabled:$c.enabled, blockedVersions:$c.blockedVersions, lastSuccessAt:$at,
           expiresAt:(if $at > 0 then $at + 86400 else 0 end), versionCode:null}
        | if (.enabled and .expiresAt > $now) then
            ([$saved.candidates[] | select(.versionCode as $v | $c.blockedVersions | index($v) == null)][0]) as $best
            | if $best then . + ($best | del(.apkId,.manifestId)) + {downloadUrl:($prefix+"/apk/"+$best.fileName)}
              else . end
          else . end
    ' >"$tmp/latest"
    jq -e 'has("versionCode") and has("expiresAt")' "$tmp/latest" >/dev/null
    file=$(jq -r '.fileName // empty' "$tmp/latest")
    if [[ -n $file ]]; then
        active="public/apk/$file"
        if [[ ! -s cache/$file ]]; then
            jq 'del(.downloadUrl,.fileName) | .versionCode=null | .expiresAt=0' "$tmp/latest" >"$tmp/invalid"
            mv "$tmp/invalid" "$tmp/latest"
            active=''
        elif [[ ! cache/$file -ef $active ]]; then
            ln "cache/$file" "$tmp/serve"
            mv -f "$tmp/serve" "$active"
        fi
    fi
    chmod 644 "$tmp/latest"
    mv -f "$tmp/latest" public/latest.json
    for file in public/apk/FeiniuMusicGo-*.apk; do
        if [[ -f $file && $file != "$active" ]]; then rm -f -- "$file"; fi
    done
    jq -c '{enabled,versionCode,expiresAt,blockedVersions}' public/latest.json
}

get() {
    local url=$1 out=$2 limit=$3 timeout=$4
    curl -q --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
        --max-redirs 5 --connect-timeout 15 --max-time "$timeout" --retry 2 \
        --max-filesize "$limit" -o "$out" "$url"
    [[ $(stat -c %s "$out") -le $limit ]]
}

validate_manifest() {
    jq -esc --argjson a "$1" '
      select(length == 1) | .[0]
      | select(.versionName == $a.versionName and .versionCode == $a.versionCode and
               .fileSize == $a.fileSize and .fileName == $a.fileName)
      | select(.minSdk | type == "number" and . == floor and . >= 28 and . <= 999)
      | select(.sha256 | test("^[0-9a-f]{64}$"))
      | select($a.digest == null or $a.digest == ("sha256:"+.sha256))
      | select(.changelog | type == "array" and length > 0 and length <= 50 and
          all(.[]; type == "string" and test("\\S") and length <= 500))
      | select(.releaseDate | (.+ "T00:00:00Z" | fromdateiso8601 | todateiso8601 | .[:10]) == .)
      | {versionCode,versionName,minSdk,fileName,fileSize,sha256,releaseDate,changelog,
         apkId:$a.apkId,manifestId:$a.manifestId}
    ' "$tmp/manifest"
}

verify_apk() {
    [[ $(stat -c %s "$1") == "$(jq -r .fileSize <<< "$2")" ]] &&
        [[ $(sha256sum "$1" | cut -d' ' -f1) == "$(jq -r .sha256 <<< "$2")" ]]
}

refresh() {
    flock -n 9 || fail 'Refresh already running'
    local page count item code file info have=0
    for ((page=1; page<=50; page++)); do
        get "https://api.github.com/repos/$repo/releases?per_page=100&page=$page" "$tmp/page.$page" 16777216 90
        count=$(jq -es 'select(length==1 and (.[0]|type=="array")) | .[0] | length' "$tmp/page.$page")
        (( count == 100 )) || break
    done
    (( page <= 50 )) || fail 'Incomplete pagination'
    jq -s --arg repo "$repo" -f releases.jq "$tmp"/page.* >"$tmp/list"
    jq -c '.[]' "$tmp/list" >"$tmp/ordered"
    : >"$tmp/accepted"
    while IFS= read -r item; do
        code=$(jq -r .versionCode <<< "$item")
        file=$(jq -r .fileName <<< "$item")
        # The release tag supplies the numeric code before any attachment is requested.
        if [[ -f cache/$code.json ]]; then
            info=$(cat "cache/$code.json")
            jq -e --argjson r "$item" '
                .versionCode==$r.versionCode and .fileName==$r.fileName and .fileSize==$r.fileSize
                and .apkId==$r.apkId and .manifestId==$r.manifestId
                and ($r.digest==null or $r.digest==("sha256:"+.sha256))
            ' <<< "$info" >/dev/null || fail "Refusing replaced release $code"
            verify_apk "cache/$file" "$info" || fail "Local cache failed verification: $code"
        else
            if (( have )) || jq -e --argjson v "$code" '.blockedVersions | index($v) != null' config.json >/dev/null; then
                continue
            fi
            get "$(jq -r .manifestUrl <<< "$item")" "$tmp/manifest" 60000 90
            if ! info=$(validate_manifest "$item"); then
                echo "Skipping invalid manifest $code" >&2
                continue
            fi
            get "$(jq -r .apkUrl <<< "$item")" "$tmp/download" "$(jq -r .fileSize <<< "$info")" 1800
            verify_apk "$tmp/download" "$info" || fail "Invalid APK $code"
            chmod 644 "$tmp/download"
            mv "$tmp/download" "cache/$file"
            printf '%s\n' "$info" >"$tmp/info"
            mv "$tmp/info" "cache/$code.json"
        fi
        printf '%s\n' "$info" >>"$tmp/accepted"
        if jq -e --argjson v "$code" '.blockedVersions | index($v) == null' config.json >/dev/null; then
            have=1
        fi
    done <"$tmp/ordered"
    flock 8
    jq -s --arg repo "$repo" --argjson at "$(date +%s)" \
        '{repository:$repo,lastSuccessAt:$at,candidates:.}' "$tmp/accepted" >"$tmp/state"
    mv "$tmp/state" cache/state.json
    publish
}

case "${1:-}" in
    refresh)
        [[ $# == 1 ]] || fail 'Usage: update.sh refresh'
        # Reapply local controls and expire stale links even if the network request fails.
        flock 8
        publish >/dev/null
        flock -u 8
        refresh ;;
    enable|disable|block|unblock)
        case "$1" in
            enable|disable) [[ $# == 1 ]] || fail 'Unexpected argument' ;;
            *) [[ $# == 2 && $2 =~ ^[1-9][0-9]{0,9}$ ]] || fail 'Expected a positive versionCode' ;;
        esac
        flock 8
        jq --arg command "$1" --argjson v "${2:-0}" '
            if $command == "block" then .blockedVersions |= (. + [$v] | unique)
            elif $command == "unblock" then .blockedVersions -= [$v]
            else .enabled = ($command == "enable") end
        ' config.json >"$tmp/config"
        valid_config "$tmp/config"
        mv "$tmp/config" config.json
        publish ;;
    *) fail 'Usage: update.sh refresh|enable|disable|block CODE|unblock CODE' ;;
esac

#!/usr/bin/env bash
# Linux integration tests, no GitHub requests or real APKs.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
dir=$(mktemp -d)
trap 'rm -rf -- "$dir"' EXIT
cp "$root/deploy/update/"{update.sh,releases.jq} "$dir/"
cp "$root/deploy/update/config.example.json" "$dir/config.json"
cd "$dir"
mkdir bin fixtures
chmod +x update.sh
cat >bin/curl <<'STUB'
#!/usr/bin/env bash
set -eu
while [[ $1 != -o ]]; do shift; done
echo "$3" >> requests
[[ ! -e offline ]] || exit 22
case "$3" in
    *'&page=1') cp fixtures/page1 "$2" ;;
    *'&page=2') cp fixtures/page2 "$2" ;;
    *'/releases/download/'*)
        file=${3##*/}; tag=${3%/*}; tag=${tag##*/}
        cp "fixtures/$tag-$file" "$2" ;;
    *) exit 99 ;;
esac
STUB
chmod +x bin/curl

release() {
    local v=0.1.$1 f=FeiniuMusicGo-0.1.$1.apk code=$((100+$1))
    local base="https://github.com/hottersquash/feiniu-music-go/releases/download/v$v/"
    local apk="fixtures/v$v-$f"
    printf 'fake-APK-%s' "$v" >"$apk"
    local size hash
    size=$(stat -c %s "$apk")
    hash=$(sha256sum "$apk" | cut -d' ' -f1)
    jq -n --arg v "$v" --arg f "$f" --arg sha "$hash" --argjson code "$code" --argjson size "$size" \
        '{versionName:$v,versionCode:$code,fileSize:$size,fileName:$f,sha256:$sha,
          minSdk:28,releaseDate:"2026-12-30",changelog:["测试升级"]}' >"fixtures/v$v-update.json"
    jq -n --arg t "v$v" --arg base "$base" --arg f "$f" --argjson size "$size" \
        '{tag_name:$t,prerelease:false,draft:false,assets:[
           {id:1,name:"update.json",state:"uploaded",size:256,browser_download_url:($base+"update.json")},
           {id:2,name:$f,state:"uploaded",size:$size,browser_download_url:($base+$f)}]}' >"fixtures/$1"
}

run() { ./update.sh "$@" >/dev/null; }
expect() { jq -e "$1" public/latest.json >/dev/null || { cat public/latest.json; exit 1; }; }
downloads() { [[ $(grep -c '\.apk$' requests || true) == "$1" ]]; }

echo '[]' >fixtures/page1
run refresh
expect '.versionCode==null and .enabled'
downloads 0
for v in 1 2 3 4 5 6 7 8 9 10; do release "$v"; done
jq -s '.' fixtures/1 >fixtures/page1
run refresh
expect '.versionCode==101 and (.downloadUrl|startswith("https://fn-music.787877.xyz/"))'
downloads 1
run refresh
downloads 1
[[ $(grep -c '/update.json$' requests) == 1 ]]

# Full first page, out-of-order numeric codes, invalid entries, duplicate and pre-release.
jq -s '[.[0],(.[1]|.draft=true),(.[2]|.prerelease=true),(.[3]|del(.assets[1])),
         (.[4]|.assets[1].browser_download_url="http://example.org/other"),
         (.[5]|.tag_name="v0.1.6-beta"),.[6],.[6],.[7]] + [range(91) | {draft:true}]' \
    fixtures/{1,2,3,4,5,6,7,8} >fixtures/page1
jq -s '.' fixtures/10 fixtures/9 >fixtures/page2
cp fixtures/v0.1.10-update.json fixtures/good
echo '{"versionCode":120}' >fixtures/v0.1.10-update.json
run refresh
expect '.versionCode==109'
downloads 2
cp fixtures/good fixtures/v0.1.10-update.json
run refresh
expect '.versionCode==110'
downloads 3
run refresh
downloads 3
last=$(jq .lastSuccessAt public/latest.json)
touch offline
run block 110
expect '.versionCode==109 and .blockedVersions==[110]'
[[ ! -e public/apk/FeiniuMusicGo-0.1.10.apk ]]
if run refresh 2>/dev/null; then exit 1; fi
expect ".versionCode==109 and .lastSuccessAt==$last"
run disable
expect '.enabled==false and (has("downloadUrl")|not)'
[[ -z $(ls -A public/apk) ]]
run enable
expect '.versionCode==109'
run unblock 110
expect ".versionCode==110 and .lastSuccessAt==$last"
downloads 3
rm offline

release 11
jq -s '.' fixtures/11 fixtures/10 >fixtures/page1
printf 'fake-APK-0.1.XX' >fixtures/v0.1.11-FeiniuMusicGo-0.1.11.apk
if run refresh 2>/dev/null; then exit 1; fi
expect ".versionCode==110 and .lastSuccessAt==$last"
[[ ! -f cache/111.json && ! -e public/apk/FeiniuMusicGo-0.1.11.apk ]]
jq '.lastSuccessAt=1' cache/state.json >state && mv state cache/state.json
touch offline
if run refresh 2>/dev/null; then exit 1; fi
expect '.versionCode==null and .expiresAt==86401 and (has("downloadUrl")|not)'
[[ -z $(ls -A public/apk) ]]
echo 'PASS: pagination, version comparison, no repeated downloads, verification, offline rollback, TTL'

# Only accept GitHub's permanent version URLs. Never take a URL from update.json.
def candidate:
  select(.draft == false and .prerelease == false)
  | .tag_name as $tag
  | $tag | capture("^v(?<major>0|[1-9][0-9]{0,5})\\.(?<minor>0|[1-9][0-9]?)\\.(?<patch>0|[1-9][0-9]?)$")
  | ((.major|tonumber)*10000 + (.minor|tonumber)*100 + (.patch|tonumber)) as $code
  | select($code > 0 and $code <= 2100000000)
  | {versionCode:$code, versionName:$tag[1:], fileName:("FeiniuMusicGo-"+$tag[1:]+".apk")};

def asset($name; $base):
  [ .assets[] | select(.name == $name) ]
  | select(length == 1) | .[0]
  | select(.state == "uploaded" and .browser_download_url == ($base + $name))
  | select((.id | type) == "number" and (.size | type) == "number" and .size > 0);

[ .[] | .[] | . as $release | try (
    candidate as $info
    | ("https://github.com/"+$repo+"/releases/download/"+.tag_name+"/") as $base
    | asset("update.json"; $base) as $manifest
    | asset($info.fileName; $base) as $apk
    | select($manifest.size <= 60000 and $apk.size <= 536870912)
    | $info + {apkId:$apk.id, manifestId:$manifest.id, fileSize:$apk.size,
        apkUrl:$apk.browser_download_url, manifestUrl:$manifest.browser_download_url,
        digest:$apk.digest}
  ) catch empty ]
| group_by(.versionCode)
| map(select(length == 1) | .[0])
| sort_by(.versionCode) | reverse

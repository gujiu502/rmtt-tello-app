$ErrorActionPreference = 'SilentlyContinue'
function Search($q, $tag) {
  $eq = [uri]::EscapeDataString($q)
  & curl.exe -s --max-time 20 -A "Mozilla/5.0 (Windows NT 10.0; Win64; x64)" ("https://html.duckduckgo.com/html/?q=" + $eq) -o "$env:TEMP\d_$tag.html"
  $html = Get-Content "$env:TEMP\d_$tag.html" -Raw
  Write-Output "--- $tag : page $($html.Length) bytes ---"
  $ms = [regex]::Matches($html, '<a rel="nofollow" class="result__a" href="([^"]+)">(.*?)</a>')
  $i = 0
  foreach ($m in $ms) {
    if ($i -ge 8) { break }
    $t = $m.Groups[2].Value -replace '<[^>]+>', ''
    $u = $m.Groups[1].Value
    if ($u -match '^http') { Write-Output ("$i. " + $t); Write-Output ("   " + $u) }
    $i++
  }
}
Search 'RoboMaster TT EXT mled matrix error' q1
Search 'RoboMaster TT led error EXT led' q2
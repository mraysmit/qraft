<#
.SYNOPSIS
Refresh the two web guides from Markdown, or report differences with -Check.
.DESCRIPTION
Run with PowerShell 7 and Pandoc 3.7.0.2 from any directory. The checked-in HTML
files contain the layout and interactive controls. Only the article between the
two markers comes from Markdown. When changing top-level chapters, also review
the navigation labels, groups and exercise targets in the surrounding HTML.
#>
[CmdletBinding()]
param([switch] $Check)

$ErrorActionPreference = 'Stop'
$start = '<!-- Begin guide -->'
$end = '<!-- End guide -->'
$stale = @()
foreach ($name in 'USER_INTERFACE', 'UI_REFERENCE') {
    $source = Join-Path $PSScriptRoot "$name.md"
    $target = Join-Path $PSScriptRoot "$name.html"
    $page = [IO.File]::ReadAllText($target)
    $left = $page.IndexOf($start, [StringComparison]::Ordinal)
    $right = $page.IndexOf($end, [StringComparison]::Ordinal)
    if ($left -lt 0 -or $right -le $left -or
        $page.LastIndexOf($start, [StringComparison]::Ordinal) -ne $left -or
        $page.LastIndexOf($end, [StringComparison]::Ordinal) -ne $right) {
        throw "Missing, repeated or misplaced guide markers in $target"
    }

    $lines = & pandoc -f gfm -t html5 --wrap=none --section-divs $source
    if ($LASTEXITCODE -ne 0 -or !$lines) { throw "Could not convert $source" }
    $article = $lines -join "`r`n"
    $article = $article -creplace 'href="(USER_INTERFACE|UI_REFERENCE)\.md(?=[#"])', 'href="$1.html'
    $updated = $page.Substring(0, $left + $start.Length) + "`r`n" + $article + "`r`n" + $page.Substring($right)
    if ($updated -ceq $page) {
        Write-Output "$name.html is current."
    } elseif ($Check) {
        $stale += "$name.html"
    } else {
        [IO.File]::WriteAllText($target, $updated)
        Write-Output "Updated $name.html."
    }
}
if ($stale.Count) { throw "Outdated guide content in $($stale -join ', ')" }

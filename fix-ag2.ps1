$f = 'C:\Users\Z13\Projects\freeway-agent\freeway-agent-backend\src\main\java\com\jujin\agent\analysis\AnalyseGraph.java'
$c = [System.IO.File]::ReadAllText($f)

# Remove corrupted trader method declaration (contains literal text not in valid Java)
$c = $c -replace '(?s)\r?\n    private static String DiagnosisPrompts\.trader\(Market m\) \{.*?\r?\n    \}\r?\n\r?\n', "`r`n`r`n"

# Remove corrupted plan method if it exists
$c = $c -replace '(?s)\r?\n    private static String DiagnosisPrompts\.plan\(Market m\) \{.*?\r?\n    \}\r?\n\r?\n', "`r`n`r`n"

# Remove pmPrompt method
$c = $c -replace '(?s)\r?\n    private static String pmPrompt\(Market m\) \{.*?\r?\n    \}\r?\n\r?\n', "`r`n`r`n"

[System.IO.File]::WriteAllText($f, $c)
Write-Output 'Cleaned up corrupted method declarations'

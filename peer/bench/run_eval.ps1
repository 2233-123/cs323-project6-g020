param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$EvalArgs
)

$argStr = ($EvalArgs | ForEach-Object { "'" + ($_ -replace "'", "'\''") + "'" }) -join " "
wsl -d Ubuntu -- bash -lc "cd /mnt/d/Sustech/Compilers/Project6 && python3 bench/eval.py $argStr"
exit $LASTEXITCODE

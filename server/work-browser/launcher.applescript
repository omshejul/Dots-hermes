set workDir to (POSIX path of (path to application support from user domain)) & "Menaka Work/"
set flag to quoted form of (workDir & "paused")
set state to do shell script "if test -f " & flag & "; then echo paused; else echo enabled; fi"
if state is "paused" then
    set toggle to "Resume Menaka"
else
    set toggle to "Pause Menaka"
end if
set prompt to "Menaka’s access is " & state & "." & return & return & "Use this profile for work accounts only. Menaka can use your signed-in sessions in her own tabs."
set choice to button returned of (display dialog prompt with title "Menaka Work" buttons {"Cancel", toggle, "Open Browser"} default button "Open Browser")
if choice is "Open Browser" then
    do shell script "/usr/bin/open -n '/Applications/Google Chrome.app' --args " & quoted form of ("--user-data-dir=" & workDir & "Profile") & " --remote-debugging-port=0 --no-first-run --no-default-browser-check --disable-sync chrome://newtab/"
else if choice is "Pause Menaka" then
    do shell script "/usr/bin/touch " & flag
else if choice is "Resume Menaka" then
    do shell script "/bin/rm -f " & flag
end if

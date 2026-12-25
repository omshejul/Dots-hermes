set workDir to (POSIX path of (path to application support from user domain)) & "Menaka Work/"
set flag to quoted form of (workDir & "paused")
set profileArg to quoted form of ("--user-data-dir=" & workDir & "Profile")
set state to do shell script "cd " & quoted form of workDir & " && if test -f paused; then echo paused; elif ! test -f extension.paired; then echo new; elif test -f extension.connected; then echo connected; else echo offline; fi"
set alternate to "Cancel"
set primary to "Open Browser"
if state is "paused" then
    set toggle to "Resume Menaka"
    set prompt to "Menaka is paused. You can open Chrome and sign in to your work accounts privately. Resume when you’re done."
else if state is "new" then
    set toggle to "Open Browser"
    set primary to "Set Up"
    set prompt to "Set Up opens OpenClaw in your work Chrome. Click Add to Chrome and confirm. In OpenClaw → Settings, choose Selected tabs. Menaka connects automatically." & return & return & "You can open the browser first to sign in privately."
else
    set toggle to "Pause Menaka"
    set prompt to "Menaka can use your work accounts in her own tabs. Pause Menaka before signing in."
    if state is "offline" then
        set alternate to "Set Up"
        set prompt to "Open Chrome to reconnect. If you removed OpenClaw, use Set Up to install it again."
    end if
end if
set choice to button returned of (display dialog prompt with title "Menaka Work" buttons {alternate, toggle, primary} default button primary)
if choice is "Pause Menaka" then
    do shell script "/usr/bin/touch " & flag
    set choice to button returned of (display dialog "Menaka is paused. Open your work browser to sign in. Reopen Menaka Work to resume." with title "Menaka Work" buttons {"Done", "Open Browser"} default button "Open Browser")
end if
if choice is not "Open Browser" and choice is not "Resume Menaka" and choice is not "Set Up" then return

-- Chrome reuses a running profile, including its original startup options.
set oldWork to do shell script "/bin/ps -xww -o command= | /usr/bin/awk -v profile=" & profileArg & " 'index($0, \"/Applications/Google Chrome.app/Contents/MacOS/Google Chrome \") == 1 && index($0, \" \" profile \" \") && / --remote-debugging-port=/ { print 1; exit }'"
if oldWork is "1" then
    display dialog "The previous Menaka Work browser is still running. Save your work, quit only that Chrome instance, then reopen Menaka Work. Leave your personal Chrome open." with title "Menaka Work" buttons {"OK"} default button "OK"
    return
end if

if choice is "Open Browser" or choice is "Set Up" then
    set destination to "chrome://newtab/"
    if choice is "Set Up" then set destination to "https://chromewebstore.google.com/detail/openclaw/kcdjddhmeafeomebliikmbpblkmkfoig"
    do shell script "/usr/bin/open -n '/Applications/Google Chrome.app' --args " & profileArg & " --profile-directory=Default --no-first-run --no-default-browser-check --disable-sync " & quoted form of destination
else if choice is "Resume Menaka" then
    do shell script "/bin/rm -f " & flag
end if

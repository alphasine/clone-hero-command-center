' Hidden auto-start launcher for the Clone Hero Bridge PC Daemon.
' Put a shortcut to this file in shell:startup to launch the daemon at logon.
' Resolves %USERPROFILE% at runtime and falls back to pythonw.exe on PATH.
Set WshShell = CreateObject("WScript.Shell")
Set FSO = CreateObject("Scripting.FileSystemObject")
Profile = WshShell.ExpandEnvironmentStrings("%USERPROFILE%")
BridgeDir = Profile & "\CloneHeroBridge"
PythonW = "pythonw.exe"
Candidates = Array( _
  Profile & "\AppData\Local\Programs\Python\Python311\pythonw.exe", _
  Profile & "\AppData\Local\Programs\Python\Python312\pythonw.exe", _
  Profile & "\AppData\Local\Programs\Python\Python313\pythonw.exe")
For Each C In Candidates
  If FSO.FileExists(C) Then
    PythonW = C
    Exit For
  End If
Next
WshShell.CurrentDirectory = BridgeDir
WshShell.Run """" & PythonW & """ """ & BridgeDir & "\ch_bridge_server.py""", 0, False

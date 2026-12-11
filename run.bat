@echo off
if not exist out call build.bat
java -cp out virtnet.Launcher conf\topology.conf %*

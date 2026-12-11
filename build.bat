@echo off
if not exist out mkdir out
javac -d out src\virtnet\*.java && echo Build OK

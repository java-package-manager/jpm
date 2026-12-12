@echo off
rem Launcher for `jvm` on the jar build of jpm: the same as `jpm jvm`. With the native binary, copy jpm.exe to
rem jvm.exe instead.
call "%~dp0jpm.cmd" jvm %*

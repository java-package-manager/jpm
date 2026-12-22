@echo off
rem Launcher for `jpmx` on the jar build of jpm: the same as `jpm x`. With the native binary, copy jpm.exe to
rem jpmx.exe instead.
call "%~dp0jpm.cmd" x %*

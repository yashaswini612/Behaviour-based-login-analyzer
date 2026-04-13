@ECHO OFF
SETLOCAL

SET MAVEN_PROJECTBASEDIR=%~dp0
SET WRAPPER_JAR=%MAVEN_PROJECTBASEDIR%\.mvn\wrapper\maven-wrapper.jar

IF NOT EXIST "%WRAPPER_JAR%" (
  ECHO Maven wrapper JAR not found.
  EXIT /B 1
)

IF "%JAVA_HOME%"=="" (
  ECHO JAVA_HOME is not set.
  EXIT /B 1
)

"%JAVA_HOME%\bin\java" -jar "%WRAPPER_JAR%" %*
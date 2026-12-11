#!/bin/bash
DIR="$( cd "$( dirname "${BASH_SOURCE[0]}" )" >/dev/null 2>&1 && pwd )"
cd "$DIR"
javac -cp "lib/ojdbc11.jar" ScmtrPortalServer.java && java -cp ".:lib/ojdbc11.jar" ScmtrPortalServer

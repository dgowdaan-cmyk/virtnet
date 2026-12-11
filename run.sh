#!/bin/sh
# ./run.sh            -> GUI + console
# ./run.sh --demo     -> GUI + automatic scripted demo   (add --fast for 1 s routing updates)
# ./run.sh --headless --demo --fast   -> console only
# ./run.sh --processes                -> every node as its own OS process
cd "$(dirname "$0")"
[ -d out ] || ./build.sh
java -cp out virtnet.Launcher conf/topology.conf "$@"

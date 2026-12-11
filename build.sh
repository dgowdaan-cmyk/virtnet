#!/bin/sh
# Compile VirtNet (needs a JDK, Java 11+)
mkdir -p out && javac -d out src/virtnet/*.java && echo "Build OK -> out/"

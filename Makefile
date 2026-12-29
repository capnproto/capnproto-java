MVN ?= mvn
JAR ?= jar
PREFIX ?= /usr/local

JAVA_SOURCES := $(shell find compiler/src/main/java runtime/src/main/java -name '*.java')

.PHONY: all clean install

all: capnpc-java.jar

capnpc-java.jar: $(JAVA_SOURCES) pom.xml compiler/pom.xml runtime/pom.xml
	$(MVN) -q -pl compiler -am -DskipTests compile
	$(JAR) --create --file $@ --main-class org.capnproto.CapnpcJavaMain \
		-C runtime/target/classes . -C compiler/target/classes .

clean:
	rm -f capnpc-java.jar capnpc-java.exe

install: capnpc-java.jar
	mkdir -p $(PREFIX)/bin
	mkdir -p $(PREFIX)/share/capnpc-java
	mkdir -p $(PREFIX)/include/capnp
	install -m 755 capnpc-java $(PREFIX)/bin/capnpc-java
	install -m 644 capnpc-java.jar $(PREFIX)/share/capnpc-java/capnpc-java.jar
	install -m 644 compiler/src/main/schema/capnp/java.capnp $(PREFIX)/include/capnp/java.capnp

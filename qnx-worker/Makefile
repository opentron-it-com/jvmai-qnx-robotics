QCC ?= qcc
CXXFLAGS ?= -Wall -Wextra -O2 -std=c++17
LDFLAGS ?= -pthread
SOURCE = worker.cpp

.PHONY: all qnx-x86_64 qnx-aarch64 clean

all: qnx-x86_64

qnx-x86_64:
	$(QCC) -Vgcc_ntox86_64 $(CXXFLAGS) $(SOURCE) -o qnx_worker $(LDFLAGS)

qnx-aarch64:
	$(QCC) -Vgcc_ntoaarch64le $(CXXFLAGS) $(SOURCE) -o qnx_worker $(LDFLAGS)

clean:
	rm -f qnx_worker

QCC ?= qcc
CPPFLAGS ?= -D_QNX_SOURCE -D_POSIX_C_SOURCE=200809L
CXXFLAGS ?= -Wall -Wextra -O2 -std=c++17
LDFLAGS ?= -lsocket
SOURCE = worker.cpp

.PHONY: all qnx-x86_64 qnx-aarch64 clean

all: qnx-x86_64

qnx-x86_64:
	@echo "QNX_HOST=$(QNX_HOST)"
	@echo "QNX_TARGET=$(QNX_TARGET)"
	$(QCC) -Vgcc_ntox86_64 $(CPPFLAGS) $(CXXFLAGS) $(SOURCE) -o qnx_worker $(LDFLAGS)

qnx-aarch64:
	@echo "QNX_HOST=$(QNX_HOST)"
	@echo "QNX_TARGET=$(QNX_TARGET)"
	$(QCC) -Vgcc_ntoaarch64le $(CPPFLAGS) $(CXXFLAGS) $(SOURCE) -o qnx_worker $(LDFLAGS)

clean:
	rm -f qnx_worker

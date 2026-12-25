//go:build !android

package main

/*
#include <stdint.h>
*/
import "C"

//export SenluoSingBoxSetBypassNetwork
func SenluoSingBoxSetBypassNetwork(netHandle C.uint64_t) {
	_ = netHandle
}

//export SenluoSingBoxEnsureProtectServer
func SenluoSingBoxEnsureProtectServer(socketPath *C.char, errorBuffer *C.char, errorCapacity C.size_t) C.int {
	_ = socketPath
	_ = errorBuffer
	_ = errorCapacity
	return 0
}

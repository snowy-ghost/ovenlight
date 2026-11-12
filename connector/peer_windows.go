package main

import (
	"errors"
	"unsafe"

	"golang.org/x/sys/windows"
)

// tokenIsAppContainer is the TokenIsAppContainer information class. x/sys doesn't name it.
const tokenIsAppContainer = 29

// ownSandbox names the sandbox this process runs in (sandboxKind), or returns "" for none
// or when its token can't be read: Windows refuses its connection anyway (listenControl),
// and this only explains why.
func ownSandbox() string {
	token := windows.GetCurrentProcessToken()
	appContainer, err := tokenAppContainer(token)
	if err != nil {
		return ""
	}
	restricted, err := token.IsRestricted()
	if err != nil {
		return ""
	}
	integrity, err := tokenIntegrity(token)
	if err != nil {
		return ""
	}
	return sandboxKind(appContainer, restricted, integrity)
}

// tokenIntegrity returns the RID of the token's mandatory integrity level (for example
// SECURITY_MANDATORY_MEDIUM_RID), the last subauthority of the integrity SID.
func tokenIntegrity(token windows.Token) (uint32, error) {
	var size uint32
	err := windows.GetTokenInformation(token, windows.TokenIntegrityLevel, nil, 0, &size)
	if err != windows.ERROR_INSUFFICIENT_BUFFER {
		return 0, errors.Join(errors.New("no size for the token's integrity level"), err)
	}
	buf := make([]byte, size)
	if err := windows.GetTokenInformation(token, windows.TokenIntegrityLevel, &buf[0], size, &size); err != nil {
		return 0, err
	}
	sid := (*windows.Tokenmandatorylabel)(unsafe.Pointer(&buf[0])).Label.Sid
	count := sid.SubAuthorityCount()
	if count == 0 {
		return 0, errors.New("the integrity SID has no subauthority")
	}
	return sid.SubAuthority(uint32(count) - 1), nil
}

// tokenAppContainer reports whether the token belongs to an AppContainer.
func tokenAppContainer(token windows.Token) (bool, error) {
	var isAC, n uint32
	if err := windows.GetTokenInformation(token, tokenIsAppContainer, (*byte)(unsafe.Pointer(&isAC)), uint32(unsafe.Sizeof(isAC)), &n); err != nil {
		return false, err
	}
	return isAC != 0, nil
}

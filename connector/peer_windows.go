package main

import (
	"errors"
	"net"
	"unsafe"

	"golang.org/x/sys/windows"
)

// sioAFUnixGetPeerPID is SIO_AF_UNIX_GETPEERPID: the process at the other end of an
// AF_UNIX connection.
const sioAFUnixGetPeerPID = 0x58000100

// tokenIsAppContainer is the TokenIsAppContainer information class. x/sys doesn't name it.
const tokenIsAppContainer = 29

// checkPeer refuses a control connection from another user, and from a sandboxed process
// of the same user (sandboxKind). Windows checks neither the socket file's access list nor
// its mandatory label when a client connects, so the daemon asks who the caller is and how
// it runs.
func checkPeer(conn net.Conn) error {
	uc, ok := conn.(*net.UnixConn)
	if !ok {
		return errors.New("not a unix socket")
	}
	raw, err := uc.SyscallConn()
	if err != nil {
		return err
	}
	var pid, n uint32
	var ioErr error
	if err := raw.Control(func(fd uintptr) {
		ioErr = windows.WSAIoctl(windows.Handle(fd), sioAFUnixGetPeerPID, nil, 0, (*byte)(unsafe.Pointer(&pid)), 4, &n, nil, 0)
	}); err != nil {
		return err
	}
	if ioErr != nil {
		return ioErr
	}
	p, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION, false, pid)
	if err != nil {
		return err
	}
	defer windows.CloseHandle(p)
	var token windows.Token
	if err := windows.OpenProcessToken(p, windows.TOKEN_QUERY, &token); err != nil {
		return err
	}
	defer token.Close()
	peer, err := token.GetTokenUser()
	if err != nil {
		return err
	}
	me, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return err
	}
	appContainer, err := tokenAppContainer(token)
	if err != nil {
		return err
	}
	restricted, err := token.IsRestricted()
	if err != nil {
		return err
	}
	integrity, err := tokenIntegrity(token)
	if err != nil {
		return err
	}
	return peerRefusal(peer.User.Sid.Equals(me.User.Sid), appContainer, restricted, integrity)
}

// ownSandbox names the sandbox this process runs in (sandboxKind), or returns "" for none
// or when its token can't be read: checkPeer is the gate, and this only explains it.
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

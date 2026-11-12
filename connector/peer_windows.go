package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"runtime"
	"time"
	"unsafe"

	winio "github.com/tailscale/go-winio"
	"golang.org/x/sys/windows"
)

// On Windows the control endpoint is a named pipe, not the unix socket of macOS and Linux:
// a pipe carries its own security descriptor, which Windows checks at every open, and it
// tells the daemon who opened it. The descriptor grants the owner alone, from medium
// integrity up, so Windows refuses another account, and a program below medium integrity,
// before the connector reads a byte. The pipe's owner is the owner's account too, which
// clients check, and it takes no clients from other computers.

// tokenIsAppContainer is the TokenIsAppContainer information class. x/sys doesn't name it.
const tokenIsAppContainer = 29

var procImpersonateNamedPipeClient = windows.NewLazySystemDLL("advapi32.dll").NewProc("ImpersonateNamedPipeClient")

// controlPipe names the pipe of the connector serving stateDir by the folder's file ID,
// which every spelling of its path shares. The folder must exist.
func controlPipe(stateDir string) (string, error) {
	p, err := windows.UTF16PtrFromString(stateDir)
	if err != nil {
		return "", err
	}
	h, err := windows.CreateFile(p, windows.FILE_READ_ATTRIBUTES, windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE|windows.FILE_SHARE_DELETE, nil, windows.OPEN_EXISTING, windows.FILE_FLAG_BACKUP_SEMANTICS, 0)
	if err != nil {
		return "", &os.PathError{Op: "open", Path: stateDir, Err: err}
	}
	defer windows.CloseHandle(h)
	var info windows.ByHandleFileInformation
	if err := windows.GetFileInformationByHandle(h, &info); err != nil {
		return "", err
	}
	return fmt.Sprintf(`\\.\pipe\ovenlight-%08x-%08x%08x`, info.VolumeSerialNumber, info.FileIndexHigh, info.FileIndexLow), nil
}

// listenControl makes the state folder's control pipe. It must be the pipe's first
// instance, so a pipe of that name that another program made first is refused, not
// joined. The caller holds lockStateDir, so no other daemon is using it.
func listenControl(stateDir string) (net.Listener, error) {
	// Connector 1.1.5 and earlier listened on a unix socket file here, which nothing uses
	// now. A rollback to one of them makes it again, and the next start removes it.
	os.Remove(socketPath(stateDir))
	name, err := controlPipe(stateDir)
	if err != nil {
		return nil, err
	}
	me, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return nil, err
	}
	sid := me.User.Sid.String()
	ln, err := winio.ListenPipe(name, &winio.PipeConfig{SecurityDescriptor: "O:" + sid + "D:P(A;;GA;;;" + sid + ")S:(ML;;NWNR;;;ME)"})
	if err != nil {
		return nil, fmt.Errorf("can't make the control pipe, which another program may hold: %w", err)
	}
	return ln, nil
}

// dialControl connects to the connector serving stateDir. It lets the connector identify
// it, not act as it, and refuses a pipe this account doesn't own: one another account
// made under the connector's name while it was stopped.
func dialControl(stateDir string, timeout time.Duration) (net.Conn, error) {
	name, err := controlPipe(stateDir)
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	conn, err := winio.DialPipeAccessImpLevel(ctx, name, windows.GENERIC_READ|windows.GENERIC_WRITE, winio.PipeImpLevelIdentification)
	if err != nil {
		return nil, err
	}
	if err := ownPipe(conn); err != nil {
		conn.Close()
		return nil, err
	}
	return conn, nil
}

// ownPipe refuses a pipe whose owner isn't this process's account.
func ownPipe(conn net.Conn) error {
	sd, err := windows.GetSecurityInfo(pipeHandle(conn), windows.SE_KERNEL_OBJECT, windows.OWNER_SECURITY_INFORMATION)
	if err != nil {
		return err
	}
	owner, _, err := sd.Owner()
	if err != nil {
		return err
	}
	me, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return err
	}
	if !owner.Equals(me.User.Sid) {
		return fmt.Errorf("the control pipe belongs to %s, not this account", owner)
	}
	return nil
}

func pipeHandle(conn net.Conn) windows.Handle {
	return windows.Handle(conn.(interface{ Fd() uintptr }).Fd())
}

// checkPeer refuses a control connection from another user, and from a sandboxed process
// of the same user (sandboxKind). The pipe's access list already keeps other users out,
// and most sandboxes too, but not every restricted token. It asks Windows who is at the
// other end of the pipe itself, never by a process ID, which another process can take
// once the caller exits. Windows tells that only once the daemon has read from the pipe.
func checkPeer(conn net.Conn) error {
	token, err := pipeClient(pipeHandle(conn))
	if err != nil {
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

// pipeClient returns the token of the pipe's client, at the identification level its
// dial grants.
func pipeClient(pipe windows.Handle) (windows.Token, error) {
	runtime.LockOSThread()
	if r, _, err := procImpersonateNamedPipeClient.Call(uintptr(pipe)); r == 0 {
		runtime.UnlockOSThread()
		return 0, err
	}
	var token windows.Token
	err := windows.OpenThreadToken(windows.CurrentThread(), windows.TOKEN_QUERY, true, &token)
	if rerr := windows.RevertToSelf(); rerr != nil {
		// The thread would go on as the client: it stays locked, so Go ends it with this
		// goroutine.
		if err == nil {
			token.Close()
		}
		return 0, rerr
	}
	runtime.UnlockOSThread()
	return token, err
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

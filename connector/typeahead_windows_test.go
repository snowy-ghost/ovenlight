package main

import (
	"fmt"
	"os"
	"strings"
	"sync"
	"testing"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

// A name pasted with a yes on the next line, all before the name prompt reads, doesn't
// answer the yes prompt after it: the yes waits in the console's input, which the prompt
// drops, not in a buffer of Go's. The command runs in a pseudo console, as in a terminal.
func TestPasteAtTheNamePromptAnswersNoYes(t *testing.T) {
	if os.Getenv("OVENLIGHT_TEST_PASTE") != "" { // the command, in the pseudo console
		open := func(name string) *os.File {
			h, err := windows.CreateFile(windows.StringToUTF16Ptr(name), windows.GENERIC_READ|windows.GENERIC_WRITE,
				windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE, nil, windows.OPEN_EXISTING, 0, 0)
			if err != nil {
				os.Exit(2)
			}
			return os.NewFile(uintptr(h), name)
		}
		os.Stdin, os.Stdout = open("CONIN$"), open("CONOUT$")
		fmt.Print("Who is the invite for? Type their name: ")
		name := readLine(os.Stdin)
		yes := askYes("Type yes to apply this change: ")
		fmt.Printf("\r\nANSWER name=%s yes=%v.\r\n", name, yes)
		os.Exit(0)
	}
	var inR, inW, outR, outW, console windows.Handle
	if err := windows.CreatePipe(&inR, &inW, nil, 0); err != nil {
		t.Fatal(err)
	}
	if err := windows.CreatePipe(&outR, &outW, nil, 0); err != nil {
		t.Fatal(err)
	}
	if err := windows.CreatePseudoConsole(windows.Coord{X: 120, Y: 30}, inR, outW, 0, &console); err != nil {
		t.Fatal(err)
	}
	windows.CloseHandle(inR)
	windows.CloseHandle(outW)
	defer windows.CloseHandle(inW)
	defer windows.CloseHandle(outR)
	defer windows.ClosePseudoConsole(console)
	var mu sync.Mutex
	var out strings.Builder
	read := func() string { mu.Lock(); defer mu.Unlock(); return out.String() }
	go func() { // the pseudo console stalls unless its output is read
		buf := make([]byte, 4096)
		for {
			var n uint32
			if windows.ReadFile(outR, buf, &n, nil) != nil || n == 0 {
				return
			}
			mu.Lock()
			out.Write(buf[:n])
			mu.Unlock()
		}
	}()
	attrs, err := windows.NewProcThreadAttributeList(1)
	if err != nil {
		t.Fatal(err)
	}
	defer attrs.Delete()
	if err := attrs.Update(windows.PROC_THREAD_ATTRIBUTE_PSEUDOCONSOLE, *(*unsafe.Pointer)(unsafe.Pointer(&console)), unsafe.Sizeof(console)); err != nil {
		t.Fatal(err)
	}
	t.Setenv("OVENLIGHT_TEST_PASTE", "1")
	si := windows.StartupInfoEx{ProcThreadAttributeList: attrs.List()}
	si.Cb = uint32(unsafe.Sizeof(si))
	line := windows.ComposeCommandLine([]string{os.Args[0], "-test.run=^TestPasteAtTheNamePromptAnswersNoYes$"})
	var pi windows.ProcessInformation
	if err := windows.CreateProcess(nil, windows.StringToUTF16Ptr(line), nil, nil, false, windows.EXTENDED_STARTUPINFO_PRESENT, nil, nil, &si.StartupInfo, &pi); err != nil {
		t.Fatal(err)
	}
	defer windows.CloseHandle(pi.Process)
	defer windows.CloseHandle(pi.Thread)
	defer windows.TerminateProcess(pi.Process, 1) // when the test fails first
	typeIn := func(s string) {
		var n uint32
		if err := windows.WriteFile(inW, []byte(s), &n, nil); err != nil {
			t.Fatal(err)
		}
	}
	typeIn("Sam\ryes\r") // one paste, before the command's first read
	wait := func(want string) bool {
		for end := time.Now().Add(30 * time.Second); time.Now().Before(end); time.Sleep(50 * time.Millisecond) {
			if strings.Contains(read(), want) {
				return true
			}
		}
		return false
	}
	if !wait("Type yes to apply this change:") {
		t.Fatalf("no yes prompt:\n%q", read())
	}
	time.Sleep(time.Second) // time to take the pasted yes, were it there
	if !strings.Contains(read(), "ANSWER") {
		typeIn("no\r")
	}
	windows.WaitForSingleObject(pi.Process, 30_000)
	if !wait("ANSWER name=Sam yes=false.") {
		t.Errorf("the pasted yes answered the prompt, or the name was lost:\n%q", read())
	}
}

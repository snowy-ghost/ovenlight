//go:build race

package main

// raceBuild is whether the tests run under -race, which makes the mailbox simulator's
// seeds several times slower, so it runs fewer of them.
const raceBuild = true

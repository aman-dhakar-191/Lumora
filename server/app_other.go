//go:build !windows

package main

import (
	"errors"
	"log"
)

// Only Windows installs the program and gives it a window; elsewhere it just serves, which the tests use.

func installed() bool                { return true }
func install() error                 { return nil }
func uninstallApp()                  {}
func setFirewall(string, bool) error { return nil }
func openWindow(page string)         { log.Printf("open %s", page) }
func openFolder(string) error        { return nil }
func showError(message string)       { log.Print(message) }
func restartAs(*updater, []byte, string, string, func()) error {
	return errors.New("updates are for Windows")
}

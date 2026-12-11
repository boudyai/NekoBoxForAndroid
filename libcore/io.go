package libcore

import (
	"archive/zip"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"

	"github.com/sagernet/sing/common"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/ulikunitz/xz"
)

const maxUnzipBytes int64 = 256 * 1024 * 1024

func Unxz(archive string, path string) error {
	i, err := os.Open(archive)
	if err != nil {
		return err
	}
	defer i.Close()

	r, err := xz.NewReader(i)
	if err != nil {
		return err
	}
	o, err := os.Create(path)
	if err != nil {
		return err
	}
	_, copyErr := io.Copy(o, r)
	closeErr := o.Close()
	return E.Errors(copyErr, closeErr)
}

func Unzip(archive string, path string) error {
	r, err := zip.OpenReader(archive)
	if err != nil {
		return err
	}
	defer r.Close()

	cleanDest := filepath.Clean(path)
	err = os.MkdirAll(cleanDest, 0o755)
	if err != nil {
		return err
	}

	var totalWritten int64
	for _, file := range r.File {
		if file.Mode()&os.ModeSymlink != 0 {
			return fmt.Errorf("zip entry is symlink: %s", file.Name)
		}

		filePath := filepath.Join(cleanDest, file.Name)
		rel, err := filepath.Rel(cleanDest, filePath)
		if err != nil || rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) || filepath.IsAbs(rel) {
			return fmt.Errorf("illegal file path in zip: %s", file.Name)
		}

		if file.FileInfo().IsDir() {
			err = os.MkdirAll(filePath, 0o755)
			if err != nil {
				return err
			}
			continue
		}

		if err := os.MkdirAll(filepath.Dir(filePath), 0o755); err != nil {
			return err
		}

		newFile, err := os.OpenFile(filePath, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o644)
		if err != nil {
			return err
		}

		zipFile, err := file.Open()
		if err != nil {
			newFile.Close()
			return err
		}

		remaining := maxUnzipBytes - totalWritten
		if remaining < 0 {
			common.Close(zipFile, newFile)
			return fmt.Errorf("zip extraction exceeds %d bytes limit", maxUnzipBytes)
		}
		written, copyErr := io.Copy(newFile, io.LimitReader(zipFile, remaining+1))
		totalWritten += written
		closeErr := common.Close(zipFile, newFile)
		if totalWritten > maxUnzipBytes {
			_ = os.Remove(filePath)
			return fmt.Errorf("zip extraction exceeds %d bytes limit", maxUnzipBytes)
		}
		if errs := E.Errors(copyErr, closeErr); errs != nil {
			return errs
		}
	}

	return nil
}

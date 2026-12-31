/*
 * read [--root ROOTFS] [--framed] PATH
 *
 * Copies the file PATH (as seen from ROOTFS, default "/"; a final symlink is followed) to
 * standard output byte for byte. A directory fails with EISDIR, a missing file with ENOENT.
 *
 * With --framed, output is written as <4-byte big-endian length><bytes> chunks and ends with
 * a chunk of length 0 only after the file has been read and closed cleanly, so callers can
 * distinguish a real empty file from a truncated stream or a silent exit 0.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <sys/stat.h>
#include <unistd.h>

#include "fsutil.h"
#include "ztroot.h"

static void write_stdout_all(const char *data, size_t size)
{
	size_t done = 0;

	while (done < size) {
		ssize_t put = write(STDOUT_FILENO, data + done, size - done);

		if (put < 0) {
			if (errno == EINTR)
				continue;
			ztroot_fail("read", "write", "stdout");
		}
		done += (size_t)put;
	}
}

static void write_frame_header(size_t length)
{
	unsigned char header[4];

	header[0] = (unsigned char)((length >> 24) & 0xff);
	header[1] = (unsigned char)((length >> 16) & 0xff);
	header[2] = (unsigned char)((length >> 8) & 0xff);
	header[3] = (unsigned char)(length & 0xff);
	write_stdout_all((const char *)header, sizeof(header));
}

int cmd_read(int argc, char **argv)
{
	const char *root = zt_take_option(&argc, argv, "--root");
	int framed = zt_take_flag(&argc, argv, "--framed");
	struct zt_path where;
	struct stat st;
	char chunk[65536];
	int rootfd, fd;

	if (argc != 2) {
		fprintf(stderr, "usage: ztroot read [--root ROOTFS] [--framed] PATH\n");
		return 2;
	}
	rootfd = zt_root_open(root != NULL ? root : "/");
	if (rootfd < 0)
		ztroot_fail("read", "open-root", root != NULL ? root : "/");
	if (zt_walk(rootfd, argv[1], 1, &where) != 0)
		ztroot_fail("read", "resolve", argv[1]);
	fd = openat(where.dirfd, where.name, O_RDONLY | O_NOFOLLOW | O_NOCTTY | O_CLOEXEC);
	if (fd < 0)
		ztroot_fail("read", "open", argv[1]);
	if (fstat(fd, &st) != 0)
		ztroot_fail("read", "stat", argv[1]);
	if (S_ISDIR(st.st_mode))
		ztroot_fail_errno("read", "open", argv[1], EISDIR);
	for (;;) {
		ssize_t count = read(fd, chunk, sizeof(chunk));

		if (count < 0) {
			if (errno == EINTR)
				continue;
			ztroot_fail("read", "read", argv[1]);
		}
		if (count == 0)
			break;
		if (framed)
			write_frame_header((size_t)count);
		write_stdout_all(chunk, (size_t)count);
	}
	if (close(fd) != 0)
		ztroot_fail("read", "close", argv[1]);
	if (framed)
		write_frame_header(0);
	return 0;
}

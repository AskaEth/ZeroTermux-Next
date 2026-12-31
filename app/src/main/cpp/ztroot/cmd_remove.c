/*
 * remove [--root ROOTFS] [--no-follow-from PREFIX] (--file | --rmdir) PATH
 *
 * Removes one entry at PATH (as seen from ROOTFS, default "/") without following a final
 * symlink and without recursing.
 *
 *  --file   Removes one regular file or symbolic link with unlinkat(0). Directories fail
 *           with EISDIR; special files (FIFOs, sockets, device nodes) fail with EINVAL.
 *  --rmdir  Removes one empty directory with unlinkat(AT_REMOVEDIR). Non-directories fail
 *           with ENOTDIR, mount points with step=mounts errno=EBUSY, and non-empty
 *           directories with ENOTEMPTY (or EEXIST on some kernels).
 *
 * With --no-follow-from PREFIX (PATH itself or an ancestor directory of PATH), every
 * component from PREFIX downward is traversed with O_NOFOLLOW so a directory swapped for a
 * symlink cannot redirect the removal; ancestors above PREFIX may still be symlinks.
 * A missing PATH fails with ENOENT. The root directory itself is refused with EBUSY.
 * Prints nothing.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "fsutil.h"
#include "ztroot.h"

/* Copies an absolute path into [out] without trailing slashes ("/" stays "/"). */
static int clean_abs_path(const char *input, char *out, size_t size)
{
	size_t length = strlen(input);

	if (input[0] != '/') {
		errno = EINVAL;
		return -1;
	}
	if (length >= size) {
		errno = ENAMETOOLONG;
		return -1;
	}
	memcpy(out, input, length + 1);
	while (length > 1 && out[length - 1] == '/')
		out[--length] = '\0';
	return 0;
}

static int walk_no_follow_from(int rootfd, const char *raw_prefix, const char *raw_path, struct zt_path *out)
{
	char prefix[PATH_MAX], path[PATH_MAX];
	size_t prefix_len;
	const char *cursor;
	int curfd;

	if (clean_abs_path(raw_prefix, prefix, sizeof(prefix)) != 0)
		return -1;
	if (clean_abs_path(raw_path, path, sizeof(path)) != 0)
		return -1;
	prefix_len = strlen(prefix);
	if (strcmp(prefix, "/") == 0) {
		cursor = path + 1;
	} else {
		if (strncmp(path, prefix, prefix_len) != 0 ||
		    (path[prefix_len] != '\0' && path[prefix_len] != '/')) {
			errno = EINVAL;
			return -1;
		}
		cursor = path + prefix_len;
		while (*cursor == '/')
			cursor++;
	}
	if (zt_walk(rootfd, prefix, 0, out) != 0)
		return -1;
	if (*cursor == '\0')
		return 0;

	/* Open the prefix directory itself with O_NOFOLLOW so it cannot have become a symlink. */
	curfd = openat(out->dirfd, out->name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
	if (curfd < 0) {
		int saved = errno;

		zt_path_close(out);
		errno = saved;
		return -1;
	}
	zt_path_close(out);

	for (;;) {
		char name[NAME_MAX + 1];
		size_t length = strcspn(cursor, "/");
		int last;

		if (length > NAME_MAX) {
			close(curfd);
			errno = ENAMETOOLONG;
			return -1;
		}
		memcpy(name, cursor, length);
		name[length] = '\0';
		if (strcmp(name, ".") == 0 || strcmp(name, "..") == 0) {
			close(curfd);
			errno = EINVAL;
			return -1;
		}
		cursor += length;
		while (*cursor == '/')
			cursor++;
		last = *cursor == '\0';
		if (last) {
			out->dirfd = curfd;
			memcpy(out->name, name, length + 1);
			out->guest[0] = '\0';
			return 0;
		}
		{
			int nextfd = openat(curfd, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
			int saved = errno;

			close(curfd);
			if (nextfd < 0) {
				errno = saved;
				return -1;
			}
			curfd = nextfd;
		}
	}
}

int cmd_remove(int argc, char **argv)
{
	const char *root = zt_take_option(&argc, argv, "--root");
	const char *no_follow_from = zt_take_option(&argc, argv, "--no-follow-from");
	int want_file = zt_take_flag(&argc, argv, "--file");
	int want_rmdir = zt_take_flag(&argc, argv, "--rmdir");
	struct zt_path where;
	struct stat st;
	int rootfd;

	if (argc != 2 || (want_file + want_rmdir) != 1) {
		fprintf(stderr, "usage: ztroot remove [--root ROOTFS] [--no-follow-from PREFIX] (--file | --rmdir) PATH\n");
		return 2;
	}
	rootfd = zt_root_open(root != NULL ? root : "/");
	if (rootfd < 0)
		ztroot_fail("remove", "open-root", root != NULL ? root : "/");
	if (no_follow_from != NULL) {
		if (walk_no_follow_from(rootfd, no_follow_from, argv[1], &where) != 0)
			ztroot_fail("remove", "resolve", argv[1]);
	} else {
		if (zt_walk(rootfd, argv[1], 0, &where) != 0)
			ztroot_fail("remove", "resolve", argv[1]);
	}
	if (strcmp(where.name, ".") == 0)
		ztroot_fail_errno("remove", "check", argv[1], EBUSY);
	if (fstatat(where.dirfd, where.name, &st, AT_SYMLINK_NOFOLLOW) != 0)
		ztroot_fail("remove", "stat", argv[1]);
	if (want_file) {
		if (!S_ISREG(st.st_mode) && !S_ISLNK(st.st_mode))
			ztroot_fail_errno("remove", "check", argv[1], S_ISDIR(st.st_mode) ? EISDIR : EINVAL);
		if (unlinkat(where.dirfd, where.name, 0) != 0)
			ztroot_fail("remove", "unlink", argv[1]);
	} else {
		struct stat opened;
		int fd;

		if (!S_ISDIR(st.st_mode))
			ztroot_fail_errno("remove", "check", argv[1], ENOTDIR);
		fd = openat(where.dirfd, where.name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
		if (fd < 0)
			ztroot_fail("remove", "open", argv[1]);
		if (fstat(fd, &opened) != 0 || opened.st_dev != st.st_dev || opened.st_ino != st.st_ino)
			ztroot_fail_errno("remove", "open", argv[1], ESTALE);
		if (ztroot_fd_is_mount_point("remove", fd))
			ztroot_fail_name("remove", "mounts", "EBUSY", argv[1], "Directory is a mount point");
		close(fd);
		if (unlinkat(where.dirfd, where.name, AT_REMOVEDIR) != 0)
			ztroot_fail("remove", "rmdir", argv[1]);
	}
	zt_path_close(&where);
	close(rootfd);
	return 0;
}

package io.github.yuroyami.kiteplayer.nfs

/**
 * What the NFS reader speaks (#1011). It is a client for reading one file or the names in one folder, and nothing more.
 *
 * - ONC RPC version 2 over TCP, with record marking (RFC 5531), and only `AUTH_SYS` credentials:
 *   a user and a group number, which the server trusts as they come. No Kerberos.
 * - The port mapper, version 2 (RFC 1833), asked for the mount and NFS ports unless the address
 *   names them.
 * - The mount protocol, version 3 (RFC 1813, appendix I): `EXPORT` to find which part of the path
 *   is the export, and `MNT` for its root handle. The reader never sends `UMNT`; a server keeps
 *   that list only as advice.
 * - NFS version 3 (RFC 1813): `LOOKUP` one path part at a time, `READLINK` for each symbolic link
 *   on the way (#1263), `GETATTR` for the size and the kind of file, `FSINFO` for the largest read,
 *   and `READ` at an offset. A folder is read with `READDIRPLUS`, or with `READDIR` and a `LOOKUP`
 *   for each name where the server has no `READDIRPLUS` (#1566).
 * - The requests come from an ordinary port, above 1023, because a phone app cannot bind a lower
 *   one. A Linux server refuses them unless the export has the `insecure` option, and the reader
 *   says so in its error.
 */
internal object NfsProtocol {
    const val PORT_MAPPER_PROGRAM: Int = 100000
    const val PORT_MAPPER_VERSION: Int = 2
    const val MOUNT_PROGRAM: Int = 100005
    const val MOUNT_VERSION: Int = 3
    const val NFS_PROGRAM: Int = 100003
    const val NFS_VERSION: Int = 3
}

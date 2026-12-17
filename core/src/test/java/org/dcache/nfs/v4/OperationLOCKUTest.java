package org.dcache.nfs.v4;

import static org.dcache.nfs.v4.NfsTestUtils.*;
import static org.dcache.nfs.v4.xdr.nfs4_prot.OPEN4_SHARE_ACCESS_READ;
import static org.junit.Assert.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import javax.security.auth.Subject;

import org.dcache.nfs.nfsstat;
import org.dcache.nfs.status.InvalException;
import org.dcache.nfs.v4.nlm.SimpleLm;
import org.dcache.nfs.v4.xdr.COMPOUND4args;
import org.dcache.nfs.v4.xdr.nfs_argop4;
import org.dcache.nfs.v4.xdr.nfs_fh4;
import org.dcache.nfs.v4.xdr.nfs_lock_type4;
import org.dcache.nfs.v4.xdr.nfs_resop4;
import org.dcache.nfs.v4.xdr.stateid4;
import org.dcache.nfs.vfs.DummyVFS;
import org.dcache.nfs.vfs.Inode;
import org.dcache.nfs.vfs.Stat;
import org.junit.Before;
import org.junit.Test;

public class OperationLOCKUTest {

    private static final byte[] LOCK_OWNER = "lock-owner".getBytes(StandardCharsets.UTF_8);

    private NFSv4StateHandler stateHandler;
    private Inode inode = Inode.forFile(new byte[] {1, 2, 3, 4});
    private nfs_fh4 fh = new nfs_fh4(inode.toNfsHandle());

    @Before
    public void setUp() {
        stateHandler = new NFSv4StateHandler();
    }

    @Test(expected = InvalException.class)
    public void testOffsetLengthOverflow() throws IOException {

        COMPOUND4args lockuArgs = new CompoundBuilder()
                .withPutfh(fh)
                .withLocku(nfs_lock_type4.READW_LT,
                        Stateids.OneStateId(),
                        0, Long.MAX_VALUE, Long.MIN_VALUE + 1) // treated as unsigned
                .build();

        CompoundContext context = new CompoundContextBuilder()
                .withStateHandler(stateHandler)
                .withCall(generateRpcCall())
                .build();

        execute(context, lockuArgs);

    }

    @Test
    public void testLockuChecksSeqid() throws Exception {

        DummyVFS vfs = new DummyVFS();
        SimpleLm lm = new SimpleLm();
        Inode root = vfs.getRootInode();
        Inode file = vfs.create(root, Stat.Type.REGULAR, "file", new Subject(), 0644);
        nfs_fh4 fileFh = new nfs_fh4(file.toNfsHandle());

        NFS4Client client = createClient(stateHandler);
        NFSv41Session session = client.createSession(1, 8196, 8192, 128, 16);
        client.reclaimComplete();

        nfs_resop4 res = executeAll(vfs, lm, session, new CompoundBuilder()
                .withPutfh(new nfs_fh4(root.toNfsHandle()))
                .withOpen("file", 0, client.getId(), OPEN4_SHARE_ACCESS_READ)
                .build());
        assertEquals(nfsstat.NFS_OK, res.getStatus());
        stateid4 openStateid = res.opopen.resok4.stateid;

        res = executeAll(vfs, lm, session, new CompoundBuilder()
                .withPutfh(fileFh)
                .withLock(nfs_lock_type4.READ_LT, 0, 10, openStateid, 0, client.getId(), LOCK_OWNER, 0)
                .build());
        assertEquals(nfsstat.NFS_OK, res.getStatus());
        // the server returns the live stateid, keep a copy of the seqid
        stateid4 first = copy(res.oplock.resok4.lock_stateid);

        res = executeAll(vfs, lm, session, new CompoundBuilder()
                .withPutfh(fileFh)
                .withLock(nfs_lock_type4.READ_LT, 20, 10, first, 0)
                .build());
        assertEquals(nfsstat.NFS_OK, res.getStatus());
        stateid4 second = copy(res.oplock.resok4.lock_stateid);
        assertEquals(first.seqid + 1, second.seqid);

        assertEquals(nfsstat.NFSERR_OLD_STATEID, locku(vfs, lm, session, fileFh, first).getStatus());
        assertEquals(nfsstat.NFSERR_BAD_STATEID,
                locku(vfs, lm, session, fileFh, new stateid4(second.other, second.seqid + 1)).getStatus());

        res = locku(vfs, lm, session, fileFh, second);
        assertEquals(nfsstat.NFS_OK, res.getStatus());
        assertEquals(second.seqid + 1, res.oplocku.lock_stateid.seqid);
    }

    private static stateid4 copy(stateid4 stateid) {
        return new stateid4(stateid.other, stateid.seqid);
    }

    private nfs_resop4 locku(DummyVFS vfs, SimpleLm lm, NFSv41Session session, nfs_fh4 fileFh, stateid4 stateid)
            throws IOException {
        return executeAll(vfs, lm, session, new CompoundBuilder()
                .withPutfh(fileFh)
                .withLocku(nfs_lock_type4.READ_LT, stateid, 0, 0, 30)
                .build());
    }

    private nfs_resop4 executeAll(DummyVFS vfs, SimpleLm lm, NFSv41Session session, COMPOUND4args args)
            throws IOException {
        CompoundContext context = new CompoundContextBuilder()
                .withStateHandler(stateHandler)
                .withLockManager(lm)
                .withFs(vfs)
                .withMinorversion(1)
                .withCall(generateRpcCall())
                .build();
        context.setSession(session);

        MDSOperationExecutor opFactory = new MDSOperationExecutor();
        nfs_resop4 last = null;
        for (nfs_argop4 arg : args.argarray) {
            last = opFactory.execute(context, arg);
            if (last.getStatus() != nfsstat.NFS_OK) {
                break;
            }
        }
        return last;
    }
}

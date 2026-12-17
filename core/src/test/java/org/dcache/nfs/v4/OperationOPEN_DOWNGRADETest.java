package org.dcache.nfs.v4;

import static org.dcache.nfs.v4.NfsTestUtils.createClient;
import static org.dcache.nfs.v4.NfsTestUtils.generateRpcCall;
import static org.dcache.nfs.v4.xdr.nfs4_prot.OPEN4_SHARE_ACCESS_READ;
import static org.dcache.nfs.v4.xdr.nfs4_prot.OPEN4_SHARE_ACCESS_WANT_NO_DELEG;
import static org.dcache.nfs.v4.xdr.nfs4_prot.OPEN4_SHARE_ACCESS_WRITE;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.io.IOException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.security.auth.Subject;

import org.dcache.nfs.nfsstat;
import org.dcache.nfs.v4.xdr.COMPOUND4args;
import org.dcache.nfs.v4.xdr.nfs_argop4;
import org.dcache.nfs.v4.xdr.nfs_fh4;
import org.dcache.nfs.v4.xdr.nfs_resop4;
import org.dcache.nfs.v4.xdr.stateid4;
import org.dcache.nfs.v4.xdr.uint32_t;
import org.dcache.nfs.vfs.DummyVFS;
import org.dcache.nfs.vfs.Inode;
import org.dcache.nfs.vfs.Stat;
import org.dcache.nfs.vfs.VirtualFileSystem;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class OperationOPEN_DOWNGRADETest {

    private NFSv4StateHandler sh;
    private VirtualFileSystem vfs;
    private Inode fsRoot;
    private NFS4Client client;
    private NFSv41Session session;
    private ExecutorService executor;

    @Before
    public void setUp() throws IOException {
        sh = new NFSv4StateHandler();
        vfs = new DummyVFS();
        fsRoot = vfs.getRootInode();
        client = createClient(sh);
        session = client.createSession(1, 8196, 8192, 128, 16);
        client.reclaimComplete();
        executor = Executors.newFixedThreadPool(2);
    }

    @After
    public void tearDown() {
        executor.shutdownNow();
    }

    @Test
    public void testDowngradeWithOldSeqidAfterOpenUpgrade() throws Exception {

        Inode file = vfs.create(fsRoot, Stat.Type.REGULAR, "file", new Subject(), 0644);

        stateid4 first = open("file", OPEN4_SHARE_ACCESS_READ);
        stateid4 upgraded = open("file", OPEN4_SHARE_ACCESS_WRITE);
        assertArrayEquals("same owner must get the same open", first.other, upgraded.other);
        assertEquals(first.seqid + 1, upgraded.seqid);

        assertEquals(nfsstat.NFSERR_OLD_STATEID, downgrade(file, first).getStatus());
        assertEquals(nfsstat.NFSERR_BAD_STATEID,
                downgrade(file, new stateid4(upgraded.other, upgraded.seqid + 1)).getStatus());

        nfs_resop4 res = downgrade(file, upgraded);
        assertEquals(nfsstat.NFS_OK, res.getStatus());
        assertEquals(upgraded.seqid + 1, res.opopen_downgrade.resok4.open_stateid.seqid);

        assertEquals(nfsstat.NFS_OK, close(file, res.opopen_downgrade.resok4.open_stateid));
        assertFalse("client state not cleaned", client.hasState());
    }

    /**
     * An OPEN_DOWNGRADE that presents an outdated seqid must not be applied after a concurrent OPEN of the same owner
     * has upgraded the open (RFC 8881 8.2.2). Otherwise the access granted by that OPEN is silently taken away.
     */
    @Test
    public void testDowngradeRacingOpenUpgrade() throws Exception {

        int iterations = Integer.getInteger("nfs4j.downgradeRace.iterations", 2000);
        CyclicBarrier barrier = new CyclicBarrier(2);

        int upgradeLost = 0;

        for (int i = 0; i < iterations; i++) {
            String name = "file-" + i;
            Inode file = vfs.create(fsRoot, Stat.Type.REGULAR, name, new Subject(), 0644);
            open(name, OPEN4_SHARE_ACCESS_READ);
            stateid4 both = open(name, OPEN4_SHARE_ACCESS_WRITE);
            int jitter = i % 64;

            Future<nfs_resop4> downgradeResult = executor.submit(() -> {
                barrier.await();
                return downgrade(file, both);
            });
            Future<stateid4> openResult = executor.submit(() -> {
                barrier.await();
                for (int s = 0; s < jitter; s++) {
                    Thread.onSpinWait();
                }
                return open(name, OPEN4_SHARE_ACCESS_WRITE);
            });

            nfs_resop4 downgraded = downgradeResult.get();
            stateid4 upgraded = openResult.get();

            if (downgraded.getStatus() == nfsstat.NFS_OK
                    && downgraded.opopen_downgrade.resok4.open_stateid.seqid > upgraded.seqid) {
                upgradeLost++;
            }

            close(file, new stateid4(both.other, 0));
        }

        assertEquals("OPEN_DOWNGRADE with an outdated seqid undid a concurrent OPEN upgrade", 0, upgradeLost);
    }

    private CompoundContext newContext() {
        CompoundContext context = new CompoundContextBuilder()
                .withStateHandler(sh)
                .withFs(vfs)
                .withMinorversion(1)
                .withCall(generateRpcCall())
                .build();
        context.setSession(session);
        return context;
    }

    private stateid4 open(String name, int access) throws IOException {
        COMPOUND4args args = new CompoundBuilder()
                .withPutfh(new nfs_fh4(fsRoot.toNfsHandle()))
                .withOpen(name, 0, client.getId(), access)
                .build();
        args.argarray[1].opopen.share_access = new uint32_t(access | OPEN4_SHARE_ACCESS_WANT_NO_DELEG);

        nfs_resop4 res = executeAll(args);
        nfsstat.throwIfNeeded(res.getStatus());
        return res.opopen.resok4.stateid;
    }

    private nfs_resop4 downgrade(Inode file, stateid4 stateid) throws IOException {
        COMPOUND4args args = new CompoundBuilder()
                .withPutfh(new nfs_fh4(file.toNfsHandle()))
                .withOpenDowngrade(stateid, 0, OPEN4_SHARE_ACCESS_READ, 0)
                .build();
        return executeAll(args);
    }

    private int close(Inode file, stateid4 stateid) throws IOException {
        COMPOUND4args args = new CompoundBuilder()
                .withPutfh(new nfs_fh4(file.toNfsHandle()))
                .withClose(stateid, 0)
                .build();
        return executeAll(args).getStatus();
    }

    private nfs_resop4 executeAll(COMPOUND4args args) throws IOException {
        CompoundContext context = newContext();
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

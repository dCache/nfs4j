package org.dcache.nfs.v4;

import static org.dcache.nfs.v4.NfsTestUtils.createClient;
import static org.dcache.nfs.v4.NfsTestUtils.generateRpcCall;
import static org.dcache.nfs.v4.xdr.nfs4_prot.OPEN4_SHARE_ACCESS_READ;
import static org.dcache.nfs.v4.xdr.nfs4_prot.OPEN4_SHARE_ACCESS_WANT_NO_DELEG;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.security.auth.Subject;

import org.dcache.nfs.ChimeraNFSException;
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

public class OperationCLOSETest {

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
    public void testCloseWithOldSeqidAfterOpenUpgrade() throws Exception {

        Inode file = vfs.create(fsRoot, Stat.Type.REGULAR, "file", new Subject(), 0644);

        stateid4 first = open("file");
        stateid4 upgraded = open("file");
        assertArrayEquals("same owner must get the same open", first.other, upgraded.other);
        assertEquals(first.seqid + 1, upgraded.seqid);

        assertEquals(nfsstat.NFSERR_OLD_STATEID, close(file, first));
        // the open must survive the refused CLOSE
        assertEquals(nfsstat.NFS_OK, close(file, upgraded));
        assertFalse("client state not cleaned", client.hasState());
    }

    /**
     * A CLOSE that presents the seqid of the first OPEN must not destroy the open when a concurrent OPEN of the same
     * owner has already advanced it (RFC 8881 8.2.2). Otherwise the client is handed a newer stateid of an open that no
     * longer exists.
     */
    @Test
    public void testCloseRacingOpenUpgrade() throws Exception {

        int iterations = Integer.getInteger("nfs4j.closeRace.iterations", 2000);
        CyclicBarrier barrier = new CyclicBarrier(2);

        int closedOk = 0;
        int closedOld = 0;
        int upgraded = 0;
        int reopened = 0;
        int destroyedOpenPublished = 0;
        int lostOpen = 0;

        for (int i = 0; i < iterations; i++) {
            String name = "file-" + i;
            Inode file = vfs.create(fsRoot, Stat.Type.REGULAR, name, new Subject(), 0644);
            stateid4 first = open(name);
            int jitter = i % 64;

            Future<Integer> closeResult = executor.submit(() -> {
                barrier.await();
                return close(file, first);
            });
            Future<stateid4> openResult = executor.submit(() -> {
                barrier.await();
                for (int s = 0; s < jitter; s++) {
                    Thread.onSpinWait();
                }
                return open(name);
            });

            int closeStatus = closeResult.get();
            stateid4 second = openResult.get();

            if (closeStatus == nfsstat.NFS_OK) {
                closedOk++;
            } else if (closeStatus == nfsstat.NFSERR_OLD_STATEID) {
                closedOld++;
            }

            boolean sameOpen = Arrays.equals(first.other, second.other);
            if (sameOpen) {
                upgraded++;
                if (closeStatus == nfsstat.NFS_OK && second.seqid > first.seqid) {
                    destroyedOpenPublished++;
                }
            } else {
                reopened++;
            }

            if (!isKnown(second)) {
                lostOpen++;
            } else {
                close(file, second);
            }
        }

        System.out.printf(
                "close-race iterations=%d closeOk=%d closeOld=%d upgraded=%d reopened=%d destroyedOpenPublished=%d lostOpen=%d%n",
                iterations, closedOk, closedOld, upgraded, reopened, destroyedOpenPublished, lostOpen);

        assertEquals("CLOSE destroyed an open that a concurrent OPEN had already upgraded", 0,
                destroyedOpenPublished);
        assertEquals("OPEN returned a stateid unknown to the server", 0, lostOpen);
    }

    private boolean isKnown(stateid4 stateid) {
        try {
            client.state(stateid);
            return true;
        } catch (ChimeraNFSException e) {
            return false;
        }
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

    private stateid4 open(String name) throws IOException {
        COMPOUND4args args = new CompoundBuilder()
                .withPutfh(new nfs_fh4(fsRoot.toNfsHandle()))
                .withOpen(name, 0, client.getId(), OPEN4_SHARE_ACCESS_READ)
                .build();
        args.argarray[1].opopen.share_access = new uint32_t(OPEN4_SHARE_ACCESS_READ | OPEN4_SHARE_ACCESS_WANT_NO_DELEG);

        nfs_resop4 res = executeAll(args);
        nfsstat.throwIfNeeded(res.getStatus());
        return res.opopen.resok4.stateid;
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

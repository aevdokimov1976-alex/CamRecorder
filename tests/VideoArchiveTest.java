package dev.vakdeveloper.camrecorder;

import java.io.*;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;

public final class VideoArchiveTest {
    private static final LocalDateTime NOW = LocalDateTime.parse("2026-12-14T17:35:00");
    private static final String ID = "_2f7b9485cb104a768390abac057c6bc1";
    private static final byte[] PAYLOAD = new byte[700_000];

    private static File clip(File dir, String stamp) throws IOException {
        File file = new File(dir,"cam_" + stamp + "_000" + ID + "_300000ms.mp4");
        Files.write(file.toPath(), PAYLOAD);
        return file;
    }

    private static void archive(File gu, File usb, int days) throws IOException {
        new VideoArchive(gu,usb,days,NOW,System.out::println).run();
    }

    private static void check(boolean condition, String failure) {
        if (!condition) throw new AssertionError(failure);
    }

    private static void localRotation(Path root) throws IOException {
        File dir = Files.createDirectory(root.resolve("rotation")).toFile();
        File oldest = clip(dir,"20261211_090000");
        File second = clip(dir,"20261212_090000");
        File incident = clip(dir,"20261214_170000");
        File ordinary = clip(dir,"20261214_173501");
        File protectedFile = new File(dir,"cam_20261210_090000_000"+ID+"_60000ms-save.mp4");
        Files.write(protectedFile.toPath(),PAYLOAD);
        File partial = new File(dir,"cam_20261214_173650_000"+ID+".partial.mp4");
        Files.write(partial.toPath(),PAYLOAD);
        File unrelated = new File(dir,"unrelated.mp4");
        Files.write(unrelated.toPath(),PAYLOAD);
        VideoArchive.request(dir,NOW);
        long segment = PAYLOAD.length;
        VideoArchive.reserveInternal(dir,6*segment,segment,0);
        check(!oldest.exists() && second.exists(), "evict only the oldest before a new clip");
        VideoArchive.reserveInternal(dir,4*segment,segment,0);
        check(!second.exists() && !ordinary.exists(), "skip incident footage while evicting ordinary clips");
        check(incident.exists() && protectedFile.exists() && unrelated.exists() && partial.exists(),
            "preserve incident, protected, unrelated and partial files");

        File remaining = clip(dir,"20261214_173600");
        try {
            VideoArchive.reserveInternal(dir,3*segment,segment,0);
            throw new AssertionError("admitted a clip above quota");
        } catch (IOException expected) {
            check(remaining.exists(), "preserve ordinary footage when reclaiming it cannot make enough room");
        }
        File lowDisk = new File(dir.getAbsolutePath()) {
            @Override public long getUsableSpace() { return segment; }
        };
        VideoArchive.reserveInternal(lowDisk,8*segment,segment,segment);
        check(!remaining.exists() && incident.exists(), "rotation preserves filesystem free space");
    }

    private static void usbRotation(Path root) throws IOException {
        File dir = Files.createDirectory(root.resolve("usbRotation")).toFile();
        File internal = Files.createDirectory(root.resolve("usbJobs")).toFile();
        File oldest = clip(dir,"20261211_090000");
        File incident = clip(dir,"20261214_170000");
        File protectedFile = new File(dir,"cam_20261210_090000_000"+ID+"_60000ms-save.mp4");
        Files.write(protectedFile.toPath(),PAYLOAD);
        VideoArchive.request(internal,NOW);
        File limit = new File(dir.getAbsolutePath()) {
            @Override public long getUsableSpace() { return 32L << 20; }
        };
        ArchiveDirectory volume = new ArchiveDirectory.Direct(limit);
        VideoArchive.reserveUsb(internal,volume,PAYLOAD.length);
        check(!oldest.exists() && incident.exists() && protectedFile.exists(),
            "USB rotation removes only the oldest ordinary clip outside a pending incident");
        try {
            VideoArchive.reserveUsb(internal,volume,PAYLOAD.length);
            throw new AssertionError("admitted a USB clip without sufficient writable space");
        } catch (IOException expected) {
            check(incident.exists() && protectedFile.exists(),"no loss when USB is full");
        }
    }

    private static void selectedTransfer(Path root) throws Exception {
        File local=Files.createDirectory(root.resolve("samples")).toFile();
        File usb=Files.createDirectory(root.resolve("selected")).toFile();
        File chosen=clip(local,"20261214_122400");
        File keep=clip(local,"20261214_122500");
        File unrelated=clip(usb,"20261010_144400");
        File dest=new File(usb,chosen.getName());
        VideoArchive archive=new VideoArchive(local,usb,7,NOW,s -> {});
        Files.write(dest.toPath(),new byte[PAYLOAD.length]);
        try {
            archive.moveSelected(chosen.getName());
            throw new AssertionError("Must detect different content of same size");
        } catch (IOException expected) {
            check(chosen.isFile() && dest.isFile(),"conflict keeps both files");
        }
        Files.delete(dest.toPath());
        try {
            archive.moveSelected("../"+keep.getName());
            throw new AssertionError("Reject path");
        } catch (IOException expected) { }
        archive.moveSelected(chosen.getName());
        check(!chosen.exists() && Arrays.equals(PAYLOAD,Files.readAllBytes(dest.toPath())),"move one clip");
        check(keep.isFile() && unrelated.isFile(),"manual action must not rotate either archive");
        File full=new File(usb.getPath()) {
            @Override public long getUsableSpace() { return 0; }
        };
        try {
            new VideoArchive(local,full,7,NOW,s -> {}).moveSelected(keep.getName());
            throw new AssertionError("No space");
        } catch (IOException expected) {
            check(keep.isFile() && unrelated.isFile(),"no rotation on a full drive");
        }
        try {
            new VideoArchive(local,(File)null,7,NOW,s -> {}).moveSelected(keep.getName());
            throw new AssertionError("No USB");
        } catch (IOException expected) {
            check(keep.isFile(),"keep local file on disconnect");
        }
    }

    public static void main(String[] args) throws Exception {
        new Random(24).nextBytes(PAYLOAD);
        Path root = Files.createTempDirectory("h9-test-");
        selectedTransfer(root);
        localRotation(root);
        usbRotation(root);
        File gu = Files.createDirectory(root.resolve("local")).toFile();
        File usb = Files.createDirectory(root.resolve("usb")).toFile();
        File incident = new File(usb,"Incident_2026-12-14");
        File expired = clip(usb,"20261207_172900");
        File retained = clip(usb,"20261207_173100");
        File foreign = Files.createFile(root.resolve("usb/unrelated.mp4")).toFile();
        File legacy = new File(usb,"cam_20261201_172900_000"+ID+"_60000ms-save.mp4");
        Files.write(legacy.toPath(), PAYLOAD);
        File midnight = clip(usb,"20261212_235900");
        File yesterday = clip(usb,"20261213_153000");
        File before = clip(usb,"20261212_235500");
        File current = clip(gu,"20261214_173200");
        File after = clip(gu,"20261214_173501");
        File partial = new File(gu,current.getName().replace("_300000ms.mp4",".partial.mp4"));
        check(current.renameTo(partial),"create active clip");
        VideoArchive.request(gu,NOW);
        archive(gu,null,7);
        archive(gu,usb,7);
        check(VideoArchive.pending(gu) && !incident.exists() && partial.exists(),"wait for keyframe");
        check(partial.renameTo(current),"publish");
        archive(gu,usb,7);
        check(!expired.exists() && retained.exists() && foreign.exists() && legacy.exists(),"7 days");
        check(!current.exists() && !after.exists() && !VideoArchive.pending(gu),"move after success");
        check(incident.list().length == 3 && before.exists(),"time bounds");
        for (File f:new File[]{midnight,yesterday,current}) {
            check(Arrays.equals(PAYLOAD,Files.readAllBytes(new File(incident,f.getName()).toPath())),"incident contents");
            check(new File(usb,f.getName()).exists(),"original in archive");
        }
        VideoArchive.request(gu,NOW.plusMinutes(1));
        archive(gu,usb,1);
        check(incident.list().length==4 && !retained.exists() && !yesterday.exists(),"repeat and prune");
        File retry = clip(gu,"20261214_173600");
        File conflict = new File(usb,retry.getName());
        Files.write(conflict.toPath(),new byte[PAYLOAD.length]);
        try {
            archive(gu,usb,7);
            throw new AssertionError("missed incorrect digest");
        } catch (IOException expected) {
            check(retry.isFile() && conflict.isFile(),"keep both files");
        }
        Files.write(conflict.toPath(),PAYLOAD);
        archive(gu,usb,7);
        check(!retry.exists(),"recover verified copy");
        File interrupted = clip(gu,"20261214_173700");
        File temp = new File(usb,"."+interrupted.getName()+".copying");
        Files.write(temp.toPath(),new byte[29]);
        archive(gu,usb,7);
        check(!temp.exists() && !interrupted.exists(),"interrupted copy retried");
        File noSpace = clip(gu,"20261214_173800");
        File full = new File(usb.getAbsolutePath()) {
            @Override public long getUsableSpace() {return 0;}
        };
        try {
            archive(gu,full,7);
            throw new AssertionError("missed full USB");
        } catch (IOException expected) {
            check(noSpace.exists() && incident.list().length==4 && conflict.exists(),"full USB");
        }
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            for (Path path:paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(path);
        }
        System.out.println("PASS");
    }
}

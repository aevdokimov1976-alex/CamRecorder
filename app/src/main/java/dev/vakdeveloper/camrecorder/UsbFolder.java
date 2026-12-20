package dev.vakdeveloper.camrecorder;

import android.app.Activity;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.os.storage.*;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStatVfs;

import java.io.*;
import java.util.*;

/** Access to a removable USB folder granted by Android's document picker. */
final class UsbFolder implements ArchiveDirectory {
    static final int REQUEST = 409;
    private static final Object FOLDERS = new Object();
    private static final String KEY = "usbTree";
    private static final String AUTHORITY = "com.android.externalstorage.documents";
    private static final int ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final String[] COLUMNS = {
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE
    };

    private final ContentResolver resolver;
    private final Uri tree;
    private final Uri uri;
    private final File mount;
    private final Context app;

    private UsbFolder(Context app, Uri tree, Uri uri, File mount) {
        this.app = app;
        this.resolver = app.getContentResolver();
        this.tree = tree;
        this.uri = uri;
        this.mount = mount;
    }

    static boolean choose(MainActivity activity) {
        if (!((RecorderApp)activity.getApplication()).accessProbe()) return false;
        Intent tree=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                ACCESS | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        if (launch(activity,tree)) return true;
        if (!RecorderStorage.legacy()) return false;

        StorageManager manager=activity.getSystemService(StorageManager.class);
        if (manager==null) return false;
        List<StorageVolume> removable=new ArrayList<>();
        for (StorageVolume volume:manager.getStorageVolumes()) {
            if (!volume.isPrimary() && volume.isRemovable() && !volume.isEmulated() &&
                    Environment.MEDIA_MOUNTED.equals(volume.getState())) removable.add(volume);
        }
        if (removable.size()==1) return scoped(activity,removable.get(0));
        if (removable.isEmpty()) return false;
        String[] names=new String[removable.size()];
        for (int i=0;i<names.length;i++) names[i]=removable.get(i).getDescription(activity);
        new android.app.AlertDialog.Builder(activity).setTitle(UiLanguage.show("Выберите накопитель"))
            .setItems(names,(dialog,index) -> {
                if (!scoped(activity,removable.get(index))) activity.usbPickerUnavailable();
            }).setNegativeButton(UiLanguage.show("Отмена"),null).show();
        return true;
    }

    @SuppressWarnings("deprecation")
    private static boolean scoped(Activity activity,StorageVolume volume) {
        return launch(activity,volume.createAccessIntent(Environment.DIRECTORY_MOVIES));
    }

    private static boolean launch(Activity activity,Intent intent) {
        if (intent==null) return false;
        try {
            activity.startActivityForResult(intent,REQUEST);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            android.util.Log.i("CamRecorder","USB consent unavailable: "+intent.getAction(),e);
            return false;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("recorder",Context.MODE_PRIVATE);
    }

    static boolean configured(Context context) {
        return ((RecorderApp)context.getApplicationContext()).accessProbe() && prefs(context).contains(KEY);
    }

    private static StorageVolume volume(Context app, String id) {
        StorageManager storage = app.getSystemService(StorageManager.class);
        if (storage != null) {
            for (StorageVolume v : storage.getStorageVolumes()) {
                if (!v.isPrimary() && v.isRemovable() && !v.isEmulated() && id.equalsIgnoreCase(v.getUuid()) &&
                        Environment.MEDIA_MOUNTED.equals(v.getState())) return v;
            }
        }
        return null;
    }

    private static String documentId(Uri tree) throws IOException {
        if (!AUTHORITY.equals(tree.getAuthority()) || !DocumentsContract.isTreeUri(tree))
            throw new IOException("Выберите папку на съёмной флешке");
        String id = DocumentsContract.getTreeDocumentId(tree);
        if (!id.matches("[A-Za-z0-9_-]+:.*")) throw new IOException("Не удалось определить флешку");
        return id;
    }

    private static UsbFolder open(Context app, Uri tree, String docId, String uuid) throws IOException {
        Uri root = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
        UsbFolder selected = new UsbFolder(app.getApplicationContext(), tree, root, new File("/storage",uuid));
        String path=docId.substring(docId.indexOf(':')+1);
        // If the user picked the archive folder itself, avoid a duplicate child.
        String archiveName = RecorderApp.publicDir(app);
        if (path.equals(archiveName) || path.endsWith("/"+archiveName)) {
            selected.files();
            return selected;
        }
        return (UsbFolder) selected.directory(archiveName);
    }

    /** Called on a worker. Retain the old selection if validation fails. */
    static String configure(Context app, Intent data) throws IOException {
        if (!((RecorderApp)app.getApplicationContext()).accessProbe())
            throw new IOException("Выбор папки USB недоступен");
        Uri granted = data.getData();
        if (granted == null || (data.getFlags() & ACCESS) != ACCESS)
            throw new IOException("Android не выдал доступ на чтение и запись");
        String id = documentId(granted);
        String uuid = id.substring(0,id.indexOf(':'));
        StorageVolume v = volume(app,uuid);
        if (v == null) throw new IOException("Выберите подключённую съёмную флешку");
        ContentResolver resolver = app.getContentResolver();
        String prior = prefs(app).getString(KEY,"");
        resolver.takePersistableUriPermission(granted, ACCESS);
        try {
            UsbFolder folder = open(app,granted,id,uuid);
            folder.verifyWrite();
            folder.directory("Diagnostics");
            if (!prefs(app).edit().putString(KEY,granted.toString()).commit())
                throw new IOException("Не удалось запомнить папку USB");
        } catch (IOException | RuntimeException failure) {
            if (!prior.equals(granted.toString())) release(resolver,granted);
            throw failure;
        }
        if (!prior.isEmpty() && !prior.equals(granted.toString())) release(resolver,Uri.parse(prior));
        return v.getDescription(app);
    }

    private void verifyWrite() throws IOException {
        Entry probe = create("cam-test-"+UUID.randomUUID()+".txt","text/plain");
        try {
            try (FileOutputStream out = probe.write()) {
                out.write(65);
                out.getFD().sync();
            }
            try (InputStream in = probe.read()) {
                if (in.read()!=65 || in.read()!=-1) throw new IOException("Проверка записи на флешку не прошла");
            }
        } finally {
            if (!probe.delete()) throw new IOException("Не удалось удалить пробный файл на USB");
        }
    }

    private static void release(ContentResolver resolver, Uri grant) {
        try { resolver.releasePersistableUriPermission(grant,ACCESS); } catch (SecurityException ignored) { }
    }

    static UsbFolder destination(Context app) throws IOException {
        if (!configured(app)) return null;
        String saved = prefs(app).getString(KEY,"");
        if (saved.isEmpty()) return null;
        Uri tree = Uri.parse(saved);
        String id = documentId(tree);
        String uuid = id.substring(0,id.indexOf(':'));
        if (volume(app,uuid) == null) return null;
        for (UriPermission grant : app.getContentResolver().getPersistedUriPermissions()) {
            if (tree.equals(grant.getUri()) && grant.isReadPermission() && grant.isWritePermission())
                return open(app,tree,id,uuid);
        }
        throw new IOException("Выберите папку USB снова · доступ отозван");
    }

    private List<DocumentEntry> children() throws IOException {
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(uri));
        List<DocumentEntry> result = new ArrayList<>();
        try (Cursor rows = resolver.query(childrenUri,COLUMNS,null,null,null)) {
            if (rows == null) throw new IOException("Нет доступа к папке USB");
            while (rows.moveToNext()) {
                Uri child = DocumentsContract.buildDocumentUriUsingTree(tree,rows.getString(0));
                result.add(new DocumentEntry(child,rows.getString(1),Document.MIME_TYPE_DIR.equals(rows.getString(2))));
            }
        }
        return result;
    }

    private DocumentEntry lookup(String name) throws IOException {
        for (DocumentEntry entry : children()) if (name.equals(entry.name)) return entry;
        return null;
    }

    @Override public List<Entry> files() throws IOException {
        List<Entry> result = new ArrayList<>();
        for (DocumentEntry entry : children()) if (!entry.directory) result.add(entry);
        return result;
    }

    @Override public Entry find(String name) throws IOException {
        DocumentEntry entry = lookup(name);
        if (entry != null && entry.directory) throw new IOException("USB · имя уже занято "+name);
        return entry;
    }

    @Override public ArchiveDirectory directory(String name) throws IOException {
        synchronized (FOLDERS) {
            DocumentEntry entry = lookup(name);
            if (entry == null) entry = createChild(name,Document.MIME_TYPE_DIR);
            if (!entry.directory) throw new IOException("USB · имя папки уже занято "+name);
            return new UsbFolder(app,tree,entry.document,mount);
        }
    }

    @Override public Entry create(String name, String mime) throws IOException {
        if (lookup(name) != null) throw new IOException("USB · имя уже занято "+name);
        return createChild(name,mime);
    }

    private DocumentEntry createChild(String name, String mime) throws IOException {
        Uri created = DocumentsContract.createDocument(resolver,uri,mime,name);
        if (created == null) throw new IOException("Не удалось создать на USB · "+name);
        DocumentEntry entry = new DocumentEntry(created,name,Document.MIME_TYPE_DIR.equals(mime));
        try {
            if (!name.equals(entry.displayName())) throw new IOException("Android изменил имя на USB · "+name);
            return entry;
        } catch (IOException | RuntimeException e) {
            try { entry.delete(); } catch (IOException | RuntimeException cleanup) { e.addSuppressed(cleanup); }
            throw e;
        }
    }

    @Override public long freeBytes() {
        if (mount.getTotalSpace() > 0) return mount.getUsableSpace();
        // The document grant can work even when stat on /storage is denied.
        try {
            for (DocumentEntry entry : children()) {
                if (entry.directory) continue;
                try (ParcelFileDescriptor fd = resolver.openFileDescriptor(entry.document,"r")) {
                    if (fd == null) continue;
                    StructStatVfs stat = Os.fstatvfs(fd.getFileDescriptor());
                    if (stat.f_blocks > 0 && stat.f_frsize > 0) return stat.f_bavail * stat.f_frsize;
                } catch (IOException | ErrnoException ignored) { }
            }
        } catch (IOException | RuntimeException ignored) { }
        // With no usable descriptor, let the provider report an out-of-space error.
        return Long.MAX_VALUE;
    }
    @Override public long totalBytes() {
        long size = mount.getTotalSpace();
        return size > 0 ? size : Long.MAX_VALUE;
    }
    @Override public boolean mounted() {
        return volume(app,mount.getName()) != null;
    }
    @Override public String temporaryName(String name) { return name+".copying.mp4"; }

    private final class DocumentEntry implements Entry {
        private final Uri document;
        private final String name;
        private final boolean directory;

        DocumentEntry(Uri document, String name, boolean directory) {
            this.document = document;
            this.name = name;
            this.directory = directory;
        }

        @Override public String name() { return name; }
        @Override public String contentUri() { return document.toString(); }
        private String displayName() throws IOException {
            try (Cursor row = resolver.query(document,new String[]{Document.COLUMN_DISPLAY_NAME},null,null,null)) {
                if (row == null || !row.moveToFirst()) throw new IOException("Документ USB недоступен");
                return row.getString(0);
            }
        }
        @Override public long size() throws IOException {
            try (ParcelFileDescriptor fd = resolver.openFileDescriptor(document,"r")) {
                if (fd == null || fd.getStatSize() < 0) throw new IOException("Не удалось проверить размер "+name);
                return fd.getStatSize();
            }
        }
        @Override public InputStream read() throws IOException {
            InputStream in = resolver.openInputStream(document);
            if (in == null) throw new IOException("Не удалось прочитать "+name);
            return in;
        }
        @Override public FileOutputStream write() throws IOException {
            ParcelFileDescriptor fd = resolver.openFileDescriptor(document,"wt");
            if (fd == null) throw new IOException("Не удалось открыть на запись "+name);
            return new ParcelFileDescriptor.AutoCloseOutputStream(fd);
        }
        @Override public boolean delete() throws IOException {
            return DocumentsContract.deleteDocument(resolver,document);
        }
        @Override public Entry rename(String newName) throws IOException {
            try {
                if (DocumentsContract.renameDocument(resolver,document,newName) == null)
                    throw new IOException("Не удалось сохранить на USB · "+newName);
            } catch (FileNotFoundException e) {
                // Android 9 can rename the file and then fail while resolving its old URI.
                DocumentEntry moved = lookup(newName);
                if (moved == null || moved.directory || lookup(name) != null) throw e;
                return moved;
            }
            DocumentEntry result = lookup(newName);
            if (result == null || result.directory) throw new IOException("Не найден записанный файл · "+newName);
            return result;
        }
    }
}

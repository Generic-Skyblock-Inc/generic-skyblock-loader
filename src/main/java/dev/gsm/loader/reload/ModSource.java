package dev.gsm.loader.reload;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.ClassNode;

final class ModSource implements AutoCloseable {
    final String modId;
    final String label;
    final List<Path> paths;
    final String version;
    final List<String> mixinConfigs;
    final Map<String, List<String[]>> entrypoints;
    final Set<String> classes;
    final Set<String> mixinClasses;
    final Set<String> mixinInterfaces;
    final Map<String, String> interfaceHashes;
    final Map<String, List<String>> depends;
    final List<Nested> nested;
    final String assetsHash;
    final String accessWidenerHash;
    private final Map<String, Object> index;
    private final List<ZipFile> zips;

    private ModSource(String modId, String label, List<Path> paths, Map<String, Object> index, List<ZipFile> zips) throws IOException {
        this.modId = modId;
        this.label = label;
        this.paths = paths;
        this.index = index;
        this.zips = zips;
        byte[] modJson = read("fabric.mod.json");
        if (modJson == null) throw new IOException(label + " has no fabric.mod.json");
        Map<String, Object> json = Json.object(Json.parse(new String(modJson, StandardCharsets.UTF_8)));
        if (!modId.equals(json.get("id"))) throw new IOException(label + " is mod " + json.get("id") + ", expected " + modId);
        this.version = String.valueOf(json.get("version"));
        List<String> configs = new ArrayList<>();
        for (Object entry : Json.array(json.get("mixins"))) {
            if (entry instanceof String name) {
                configs.add(name);
            } else {
                Map<String, Object> object = Json.object(entry);
                Object environment = object.getOrDefault("environment", "*");
                if (object.get("config") instanceof String name && !"server".equals(environment)) configs.add(name);
            }
        }
        this.mixinConfigs = List.copyOf(configs);
        Map<String, List<String[]>> points = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : Json.object(json.get("entrypoints")).entrySet()) {
            List<String[]> values = new ArrayList<>();
            for (Object value : Json.array(entry.getValue())) {
                if (value instanceof String text) values.add(new String[]{"default", text});
                else {
                    Map<String, Object> object = Json.object(value);
                    values.add(new String[]{String.valueOf(object.getOrDefault("adapter", "default")), String.valueOf(object.get("value"))});
                }
            }
            points.put(entry.getKey(), List.copyOf(values));
        }
        this.entrypoints = Collections.unmodifiableMap(points);
        Map<String, List<String>> dependencies = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : Json.object(json.get("depends")).entrySet()) {
            List<String> ranges = new ArrayList<>();
            for (Object range : Json.array(entry.getValue())) ranges.add(String.valueOf(range));
            dependencies.put(entry.getKey(), List.copyOf(ranges));
        }
        this.depends = Collections.unmodifiableMap(dependencies);
        List<Nested> jars = new ArrayList<>();
        for (Object jar : Json.array(json.get("jars"))) {
            String file = String.valueOf(Json.object(jar).get("file"));
            jars.add(Nested.of(file, read(file)));
        }
        this.nested = List.copyOf(jars);
        Object widener = json.containsKey("accessWidener") ? json.get("accessWidener") : json.get("classTweaker");
        byte[] widenerBytes = widener instanceof String path ? read(path) : null;
        this.accessWidenerHash = widener == null ? null : widenerBytes == null ? "missing" : sha256(widenerBytes);
        TreeMap<String, Object> assets = new TreeMap<>();
        for (Map.Entry<String, Object> entry : index.entrySet()) {
            if (entry.getKey().startsWith("assets/")) assets.put(entry.getKey(), entry.getValue());
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String asset : assets.keySet()) {
                digest.update(asset.getBytes(StandardCharsets.UTF_8));
                byte[] data = read(asset);
                if (data != null) digest.update(data);
            }
            this.assetsHash = HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        Set<String> classNames = new HashSet<>();
        for (String resource : index.keySet()) {
            if (resource.endsWith(".class") && !resource.startsWith("META-INF/")) classNames.add(resource.substring(0, resource.length() - 6));
        }
        this.classes = Collections.unmodifiableSet(classNames);
        Set<String> mixins = new HashSet<>();
        Set<String> interfaces = new HashSet<>();
        Map<String, String> hashes = new HashMap<>();
        for (String config : mixinConfigs) {
            byte[] data = read(config);
            if (data == null) throw new IOException(label + " is missing mixin config " + config);
            Map<String, Object> object = Json.object(Json.parse(new String(data, StandardCharsets.UTF_8)));
            String pkg = String.valueOf(object.getOrDefault("package", "")).replace('.', '/');
            for (String key : List.of("mixins", "client")) {
                for (Object name : Json.array(object.get(key))) {
                    String internal = (pkg.isEmpty() ? "" : pkg + "/") + String.valueOf(name).replace('.', '/');
                    mixins.add(internal);
                    byte[] bytes = read(internal + ".class");
                    if (bytes != null && isInterface(bytes)) {
                        interfaces.add(internal);
                        hashes.put(internal, sha256(bytes));
                    }
                }
            }
        }
        for (String itf : interfaces) {
            for (String used : references(read(itf + ".class"))) {
                if (classNames.contains(used) && !interfaces.contains(used)) {
                    throw new IOException("mixin interface " + itf.replace('/', '.') + " uses mod class " + used.replace('/', '.') + ", which would load twice; move that type out of the interface or make it a mixin interface");
                }
            }
        }
        this.mixinClasses = Collections.unmodifiableSet(mixins);
        this.mixinInterfaces = Collections.unmodifiableSet(interfaces);
        this.interfaceHashes = Collections.unmodifiableMap(hashes);
    }

    static ModSource open(String modId, List<Path> originals, Path snapshotRoot, String label) throws IOException {
        return open(modId, originals, snapshotRoot, label, null);
    }

    static ModSource open(String modId, List<Path> originals, Path snapshotRoot, String label, String sha256) throws IOException {
        List<Path> normalized = new ArrayList<>();
        for (Path path : originals) {
            Path absolute = path.toAbsolutePath().normalize();
            if (!Files.exists(absolute)) throw new IOException("mod source " + absolute + " does not exist");
            normalized.add(absolute);
        }
        if (normalized.isEmpty()) throw new IOException("mod source for " + modId + " is empty");
        List<Path> paths = snapshotRoot == null ? normalized : snapshot(normalized, snapshotRoot);
        if (sha256 != null && (paths.size() != 1 || Files.isDirectory(paths.get(0)) || !sha256.equalsIgnoreCase(sha256(Files.readAllBytes(paths.get(0)))))) {
            throw new IOException(label + " does not match its verified sha-256");
        }
        Map<String, Object> index = new HashMap<>();
        List<ZipFile> zips = new ArrayList<>();
        try {
            for (Path path : paths) {
                if (Files.isDirectory(path)) {
                    try (Stream<Path> walk = Files.walk(path)) {
                        for (Path file : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                            index.putIfAbsent(path.relativize(file).toString().replace('\\', '/'), file);
                        }
                    }
                } else {
                    ZipFile zip = new ZipFile(path.toFile());
                    zips.add(zip);
                    for (ZipEntry entry : Collections.list(zip.entries())) {
                        if (!entry.isDirectory()) index.putIfAbsent(entry.getName(), new Object[]{zip, entry});
                    }
                }
            }
            return new ModSource(modId, label, List.copyOf(paths), index, zips);
        } catch (IOException | RuntimeException e) {
            for (ZipFile zip : zips) zip.close();
            throw e;
        }
    }

    private static List<Path> snapshot(List<Path> originals, Path root) throws IOException {
        Path dir = Files.createDirectories(root).resolve("gen-" + System.currentTimeMillis() + "-" + System.nanoTime() % 100000);
        Files.createDirectories(dir);
        List<Path> copies = new ArrayList<>();
        for (int i = 0; i < originals.size(); i++) {
            Path source = originals.get(i);
            if (Files.isDirectory(source)) {
                Path copy = dir.resolve(Integer.toString(i));
                try (Stream<Path> walk = Files.walk(source)) {
                    for (Path file : (Iterable<Path>) walk::iterator) {
                        Path destination = copy.resolve(source.relativize(file).toString());
                        if (Files.isDirectory(file)) Files.createDirectories(destination);
                        else Files.copy(file, destination, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                copies.add(copy);
            } else {
                Path copy = dir.resolve(i + ".jar");
                Files.copy(source, copy, StandardCopyOption.REPLACE_EXISTING);
                copies.add(copy);
            }
        }
        return copies;
    }

    byte[] read(String resource) {
        Object location = index.get(resource);
        if (location == null) return null;
        try {
            if (location instanceof Path file) return Files.readAllBytes(file);
            Object[] entry = (Object[]) location;
            try (InputStream in = ((ZipFile) entry[0]).getInputStream((ZipEntry) entry[1])) {
                return in.readAllBytes();
            }
        } catch (IOException e) {
            return null;
        }
    }

    URL[] urls() {
        URL[] urls = new URL[paths.size()];
        for (int i = 0; i < urls.length; i++) {
            try {
                urls[i] = paths.get(i).toUri().toURL();
            } catch (MalformedURLException e) {
                throw new IllegalStateException(e);
            }
        }
        return urls;
    }

    record Nested(String file, String sha256, String id, String version, String sampleClass) {
        static Nested of(String file, byte[] data) {
            if (data == null) return new Nested(file, "missing", null, null, null);
            String id = null;
            String version = null;
            String sample = null;
            try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(data))) {
                for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                    String name = entry.getName();
                    if (name.equals("fabric.mod.json")) {
                        Map<String, Object> json = Json.object(Json.parse(new String(zip.readAllBytes(), StandardCharsets.UTF_8)));
                        id = json.get("id") instanceof String text ? text : null;
                        version = json.get("version") instanceof String text ? text : null;
                    } else if (sample == null && name.endsWith(".class") && !name.startsWith("META-INF/") && !name.endsWith("module-info.class")) {
                        sample = name;
                    }
                }
            } catch (IOException | RuntimeException e) {
                ReloadLog.debug("hot reload: could not inspect bundled jar %s: %s", file, e);
            }
            return new Nested(file, ModSource.sha256(data), id, version, sample);
        }

        String label() {
            return id == null ? file : id + " " + version;
        }
    }

    private static Set<String> references(byte[] bytes) {
        Set<String> names = new HashSet<>();
        new ClassReader(bytes).accept(new ClassRemapper(new ClassNode(), new Remapper() {
            @Override
            public String map(String internalName) {
                names.add(internalName);
                return internalName;
            }
        }), 0);
        return names;
    }

    private static boolean isInterface(byte[] bytes) {
        if (bytes.length < 10) return false;
        ClassReader reader = new ClassReader(bytes);
        return (reader.getAccess() & Opcodes.ACC_INTERFACE) != 0;
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        for (ZipFile zip : zips) {
            try {
                zip.close();
            } catch (IOException ignored) {
            }
        }
    }
}

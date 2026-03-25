package app;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * SenseFaceReader
 * ===============
 * Lee los archivos USB exportados por el SenseFace 2A (y otros ZKTeco modernos)
 * y genera el JSON que consume el sistema HorariosServer.
 *
 * Archivos requeridos en la carpeta USB:
 *   options.u          → número de serie, IP, modelo
 *   user.u             → usuarios registrados
 *   BKtransaction.dat  → marcaciones de asistencia
 *
 * Uso:
 *   SenseFaceReader reader = new SenseFaceReader("/ruta/al/usb/1_accudata");
 *   String json = reader.generarJson();
 *   System.out.println(json);
 *
 * Sin dependencias externas — solo Java SE 8+.
 */
public class SenseFaceReader {

    // ── Epoch ZKTeco: 1 de enero del año 2000 ─────────────────────────────────
    // Los timestamps en los archivos .dat son segundos desde esta fecha,
    // NO desde 1970 como el Unix estándar.
    private static final LocalDateTime ZK_EPOCH =
            LocalDateTime.of(2000, 1, 1, 0, 0, 0);

    private static final DateTimeFormatter ISO_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private final Path carpeta;

    public SenseFaceReader(String rutaCarpeta) {
        this.carpeta = Paths.get(rutaCarpeta);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // MODELOS INTERNOS
    // ─────────────────────────────────────────────────────────────────────────

    public static class Marcacion {
        public String userId;
        public String timestamp;
    }

    public static class Usuario {
        public int    uid;
        public String password  = "";
        public String userId    = "";
        public String groupId   = "";
        public String name      = "";
        public int    privilege = 0;
    }

    public static class Resultado {
        public String          numeroSerie      = "";
        public String          horaTerminal     = "";
        public String          modelo           = "";
        public int             totalMarcaciones = 0;
        public List<Marcacion> marcaciones      = new ArrayList<>();
        public List<Usuario>   usuarios         = new ArrayList<>();
    }

    // ─────────────────────────────────────────────────────────────────────────
    // API PÚBLICA
    // ─────────────────────────────────────────────────────────────────────────

    public Resultado leer() throws IOException {
        Resultado r = new Resultado();

        leerOptions(r);
        leerUsuarios(r);
        leerMarcaciones(r);

        r.totalMarcaciones = r.marcaciones.size();
        // hora_terminal no viene en el USB; se pone la hora actual como placeholder
        r.horaTerminal = LocalDateTime.now().format(ISO_FMT);

        return r;
    }

    public String generarJson() throws IOException {
        Resultado r = leer();
        return toJson(r);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // options.u  →  numero_serie, modelo
    // ─────────────────────────────────────────────────────────────────────────

    private void leerOptions(Resultado r) throws IOException {
        Path path = carpeta.resolve("options.u");
        if (!Files.exists(path)) return;

        for (String linea : Files.readAllLines(path)) {
            linea = linea.trim();
            int eq = linea.indexOf('=');
            if (eq < 0) continue;
            String clave = linea.substring(0, eq).trim();
            String valor = linea.substring(eq + 1).trim();

            switch (clave) {
                case "SN":         r.numeroSerie = valor; break;
                case "DeviceName": r.modelo      = valor; break;
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // user.u  →  lista de usuarios
    //
    // Formato binario ZKTeco:
    //   [1 byte tabla_id=1] [1 byte num_campos] [num_campos bytes de índices]
    //   [valores en orden: campos 'i'=1 byte, 's'=1 byte longitud + N bytes texto]
    //
    // Esquema (de tabledesc.u):
    //   user=1, UID=i1, CardNo=i2, Pin=s3, Password=s4, Group=i5,
    //   StartTime=i6, EndTime=i7, Name=s8, Privilege=i9,
    //   SuperAuthorize=i10, LargeCardNo=s11
    // ─────────────────────────────────────────────────────────────────────────

    private void leerUsuarios(Resultado r) throws IOException {
        Path path = carpeta.resolve("user.u");
        if (!Files.exists(path)) return;

        byte[] data = Files.readAllBytes(path);
        int pos = 0;

        while (pos < data.length) {
            int tablaId = data[pos] & 0xFF;
            pos++;

            if (tablaId != 1) continue;   // solo tabla "user"
            if (pos >= data.length) break;

            int numCampos = data[pos] & 0xFF;
            pos++;

            if (pos + numCampos > data.length) break;
            int[] indices = new int[numCampos];
            for (int i = 0; i < numCampos; i++) {
                indices[i] = data[pos++] & 0xFF;
            }

            // Tipos de los 11 campos de user (índice 1..11)
            // i=entero 1 byte, s=string prefijado por longitud
            char[] tipos = {'i','i','s','s','i','i','i','s','i','i','s'};

            Map<Integer, Object> campos = new LinkedHashMap<>();
            boolean ok = true;

            for (int k = 0; k < numCampos && ok; k++) {
                int idx  = indices[k];
                char tipo = (idx >= 1 && idx <= 11) ? tipos[idx - 1] : 'i';

                try {
                    if (tipo == 'i') {
                        campos.put(idx, data[pos++] & 0xFF);
                    } else {
                        int slen = data[pos++] & 0xFF;
                        String s = new String(data, pos, slen, "UTF-8");
                        pos += slen;
                        campos.put(idx, s);
                    }
                } catch (Exception e) {
                    ok = false;
                }
            }

            if (!ok) continue;

            Usuario u = new Usuario();
            u.uid       = toInt(campos.get(1));
            // CardNo (idx 2) → no lo necesitamos en el JSON
            u.userId    = toStr(campos.get(4));    // Password = CI/legajo
            u.groupId   = "";
            u.privilege = toInt(campos.get(9));

            // Nombre: preferir LargeCardNo (idx 11) que tiene el nombre completo
            String nombre8  = toStr(campos.get(8));   // Name
            String nombre11 = toStr(campos.get(11));  // LargeCardNo
            u.name = (nombre11.length() > nombre8.length()) ? nombre11 : nombre8;
            u.name = u.name.trim().toUpperCase();

            if (u.uid > 0) {
                r.usuarios.add(u);
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // BKtransaction.dat  →  marcaciones
    //
    // Estructura del archivo:
    //   Header: [1b len_SN][SN][1b len_FW][FW][1b len_desc][bloque_descriptor]
    //
    // El bloque descriptor contiene: [3 bytes padding][1b num_campos][campos...]
    // Cada campo del descriptor: [tipo(1)][tamaño_bytes(1)][padding(1)]
    // Campos de transaction: Cardno(4) Pin(4) Verified(1) DoorID(1) EventType(1) InOutState(1) Time(4)
    //
    // Estructura REAL de cada registro (28 bytes totales con padding):
    //   Offset  0: Cardno      (4 bytes, uint32 LE)
    //   Offset  4: desconocido (1 byte, siempre 0x00)
    //   Offset  5: Pin/user_id (4 bytes, uint32 LE)  ← identificador de persona
    //   Offset  9: desconocido (4 bytes, siempre 0x00)
    //   Offset 13: Verified    (1 byte)  — 1=Cara/Huella, 3=Tarjeta
    //   Offset 14: DoorID      (1 byte)
    //   Offset 15: EventType   (1 byte)  — 0=Normal, 3=Card-fail, 27=Acceso OK
    //   Offset 16: InOutState  (1 byte)  — 0=Entrada, 1=Salida
    //   Offset 17: Timestamp   (4 bytes, uint32 LE, segundos desde 2000-01-01)
    //   Offset 21: padding     (7 bytes, ceros)
    //   TOTAL = 28 bytes
    //
    // Pin (int) en marcaciones = user_id (string) en usuarios
    // ─────────────────────────────────────────────────────────────────────────

    private LocalDateTime decodeZkTime(long ts) {
        long segundosDia = 24 * 3600;
        long segundosMes = 31 * segundosDia;
        long segundosAnio = 12 * segundosMes;

        int year = (int) (ts / segundosAnio) + 2000;
        ts %= segundosAnio;
        int month = (int) (ts / segundosMes) + 1;
        ts %= segundosMes;
        int day = (int) (ts / segundosDia) + 1;
        ts %= segundosDia;
        int hour = (int) (ts / 3600);
        int minute = (int) ((ts % 3600) / 60);
        int second = (int) (ts % 60);

        return LocalDateTime.of(year, month, day, hour, minute, second);
    }

    // Tamaño fijo de cada registro de transacción en SenseFace 2A
    private static final int RECORD_SIZE = 28;

    private void leerMarcaciones(Resultado r) throws IOException {
        Path path = carpeta.resolve("BKtransaction.dat");
        if (!Files.exists(path)) return;

        byte[] data = Files.readAllBytes(path);
        int pos = 0;

        // 1. Saltar Header (SN + FW + Descriptor)
        try {
            int snLen = data[pos++] & 0xFF; pos += snLen;
            int fwLen = data[pos++] & 0xFF; pos += fwLen;
            int dscLen = data[pos++] & 0xFF; pos += dscLen;
        } catch (Exception e) { return; }

        // Rango de seguridad para timestamps (2024 a 2030 en formato ZK)
        long MIN_TS = segundosDesde2000(2024, 1, 1);
        long MAX_TS = segundosDesde2000(2030, 1, 1);

        // 2. Búsqueda por ventana deslizante (Scanner)
        // En el SenseFace, el timestamp suele estar 12 bytes después del PIN
        for (int i = pos; i <= data.length - 4; i++) {
            long tsRaw = readUInt32LE(data, i);

            // Si encontramos un timestamp válido dentro del rango
            if (tsRaw >= MIN_TS && tsRaw <= MAX_TS) {

                // Retrocedemos para buscar el PIN (User ID)
                // Según tu binario, el ID está 12 o 13 bytes antes del timestamp
                long pin = readUInt32LE(data, i - 12);

                // Si el PIN es coherente (mayor a 0), es una marcación real
                if (pin > 0) {
                    Marcacion m = new Marcacion();
                    m.userId = String.valueOf(pin);
                    m.timestamp = decodeZkTime(tsRaw).format(ISO_FMT);

                    // Evitar duplicados por si el scanner pisa el mismo registro
                    if (r.marcaciones.stream().noneMatch(x -> x.timestamp.equals(m.timestamp))) {
                        r.marcaciones.add(m);
                    }
                    // Saltamos el resto del registro para ir al siguiente
                    i += 20;
                }
            }
        }
        r.marcaciones.sort(Comparator.comparing(m -> m.timestamp));
    }

    /** Fallback: búsqueda por timestamp para modelos con estructura de registro diferente. */
    private void leerMarcacionesFallback(Resultado r, byte[] raw, long MIN_TS, long MAX_TS) {
        Set<Integer> offsetsUsados = new HashSet<>();

        for (int i = 17; i <= raw.length - 4; i++) {
            long tsRaw = readUInt32LE(raw, i);
            if (tsRaw < MIN_TS || tsRaw > MAX_TS) continue;

            boolean cerca = false;
            for (int usado : offsetsUsados) {
                if (Math.abs(i - usado) < 4) { cerca = true; break; }
            }
            if (cerca || i < 17) continue;

            // Estructura SenseFace 2A: Pin en offset base+5, TS en offset base+17
            // → desde el TS, Pin está en i-12
            long pin    = readUInt32LE(raw, i - 12);
            long cardno = readUInt32LE(raw, i - 17);
            int  evento = raw[i - 2] & 0xFF;
            int  inout  = raw[i - 1] & 0xFF;

            long userId = (pin > 0) ? pin : cardno;
            if (userId == 0) continue;

            offsetsUsados.add(i);
            LocalDateTime dt = ZK_EPOCH.plusSeconds(tsRaw);

            Marcacion m = new Marcacion();
            m.userId    = String.valueOf(userId);
            m.timestamp = dt.format(ISO_FMT);
            r.marcaciones.add(m);
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SERIALIZACIÓN JSON  (sin librerías externas)
    // ─────────────────────────────────────────────────────────────────────────

    private String toJson(Resultado r) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"numero_serie\": ").append(jsonStr(r.numeroSerie)).append(",\n");
        sb.append("  \"marcaciones\": [\n");

        for (int i = 0; i < r.marcaciones.size(); i++) {
            Marcacion m = r.marcaciones.get(i);
            sb.append("    {\n");
            sb.append("      \"user_id\": ").append(jsonStr(m.userId)).append(",\n");
            sb.append("      \"timestamp\": ").append(jsonStr(m.timestamp)).append("\n");
            sb.append("    }");
            if (i < r.marcaciones.size() - 1) sb.append(",");
            sb.append("\n");
        }

        sb.append("  ],\n");
        sb.append("  \"usuarios\": [\n");

        for (int i = 0; i < r.usuarios.size(); i++) {
            Usuario u = r.usuarios.get(i);
            sb.append("    {\n");
            sb.append("      \"uid\": ").append(u.uid).append(",\n");
            sb.append("      \"password\": ").append(jsonStr(u.password)).append(",\n");
            sb.append("      \"user_id\": ").append(jsonStr(u.userId)).append(",\n");
            sb.append("      \"group_id\": ").append(jsonStr(u.groupId)).append(",\n");
            sb.append("      \"name\": ").append(jsonStr(u.name)).append(",\n");
            sb.append("      \"privilege\": ").append(u.privilege).append("\n");
            sb.append("    }");
            if (i < r.usuarios.size() - 1) sb.append(",");
            sb.append("\n");
        }

        sb.append("  ],\n");
        sb.append("  \"hora_terminal\": ").append(jsonStr(r.horaTerminal)).append(",\n");
        sb.append("  \"modelo\": ").append(jsonStr(r.modelo)).append(",\n");
        sb.append("  \"total_marcaciones\": ").append(r.totalMarcaciones).append("\n");
        sb.append("}");

        return sb.toString();
    }

    // ─────────────────────────────────────────────────────────────────────────
    // UTILIDADES
    // ─────────────────────────────────────────────────────────────────────────

    /** Lee un uint32 little-endian desde un byte array. */
    private static long readUInt32LE(byte[] data, int offset) {
        return ((long)(data[offset]     & 0xFF))
                | ((long)(data[offset + 1] & 0xFF) <<  8)
                | ((long)(data[offset + 2] & 0xFF) << 16)
                | ((long)(data[offset + 3] & 0xFF) << 24);
    }

    /** Segundos transcurridos desde el epoch ZK (2000-01-01) hasta un año dado. */
    private static long segundosDesde2000(int year, int month, int day) {
        LocalDateTime target = LocalDateTime.of(year, month, day, 0, 0, 0);
        return java.time.Duration.between(ZK_EPOCH, target).getSeconds();
    }

    private static int toInt(Object o) {
        if (o instanceof Integer) return (Integer) o;
        return 0;
    }

    private static String toStr(Object o) {
        if (o instanceof String) {
            String s = (String) o;
            // Limpiar bytes nulos
            return s.replace("\0", "").trim();
        }
        return "";
    }

    private static String jsonStr(String s) {
        if (s == null) s = "";
        // Escapar caracteres especiales JSON
        s = s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
        return "\"" + s + "\"";
    }

    // ─────────────────────────────────────────────────────────────────────────
    // MAIN — ejemplo de uso
    // ─────────────────────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        String carpeta = args.length > 0 ? args[0] : "E:\\1_accudata";

        SenseFaceReader reader = new SenseFaceReader(carpeta);
        String json = reader.generarJson();

        System.out.println(json);

        // Opcionalmente guardar en archivo
        String salida = "accudata_export.json";
        Files.write(Paths.get(salida), json.getBytes("UTF-8"));
        System.out.println("\n✅ JSON guardado en: " + salida);
    }
}

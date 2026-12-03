import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.StringTokenizer;

import btools.statcoding.BitInputStream;
import btools.statcoding.BitOutputStream;
import btools.statcoding.huffman.HuffmanEncoder;
import btools.statcoding.huffman.HuffmanDecoder;

/**
 * Container for a 1 Square-KM Raster Tile of 1m Resolution Lidar Data, can be
 * DOM1 ("Digitales Oberflaechen Modell") or DGM1 ("Digitales Gelaende Modell")
 * <br><br>
 * Coordinate System is UTM (Universal Transverse Mercator)
 * <br><br>
 * NO-DATA pixels are treated as 0-elevation for simplicity
 * (don't know if NO-DATA is used in DEM1 data)
 */
public class DEM1LidarTile {

    private int[] data; // array holding the elevation data in centi-meter
    private String dataType; // "dom1" or "dgm1"
    private int utmZone; // the UTM zone the x-coordinates refer to (usually 32)
    private int xBaseKm; // x-coordinate of the lower-left corner in KM
    private int yBaseKm; // y-coordinate of the lower-left corner in KM
    private int resolution; // resolution in meter (should be 1)

    public int[] getData() {
        return data;
    }

    public String getDataType() {
        return dataType;
    }

    public int getUtmZone() {
        return utmZone;
    }

    public int getXBaseKm() {
        return xBaseKm;
    }

    public int getYBaseKm() {
        return yBaseKm;
    }

    public int getResolution() {
        return resolution;
    }

    public boolean parseMetadataFromFileName(String fileName) {

        if (fileName.endsWith(".xyz") || fileName.endsWith(".tif") || fileName.endsWith(".lz")) {
            try {
                fileName = fileName.substring(Math.max(fileName.lastIndexOf('/'), fileName.lastIndexOf('\\')) + 1);
                StringTokenizer tk = new StringTokenizer(fileName, "_");
                String type = tk.nextToken();
                utmZone = Integer.parseInt(tk.nextToken());
                xBaseKm = Integer.parseInt(tk.nextToken());
                yBaseKm = Integer.parseInt(tk.nextToken());
                resolution = Integer.parseInt(tk.nextToken());
                dataType = type; // assign late to have that as a valid marker
                return true;
            } catch (NumberFormatException nfe) {
                return false;
            }
        }
        return false;
    }

    
    /**
     * Read lidar from a stream in XYZ text format<br>
     * Expects 1000*1000 pixels (1 Square km, 1m resolution)<br>
     * <br>
     * Example data line is:<br> {@code 428007.00 5594000.00  194.83}
     *
     * @param inputStream the input stream to read from
     */
    public void readXYZData(InputStream inputStream) throws IOException {

        if (dataType == null) {
            throw new RuntimeException("use parseMetadataFromFileName() before reading data");
        }

        BufferedReader br = new BufferedReader(new InputStreamReader(inputStream));
        data = new int[1000000];
        for (;;) {
            String line = br.readLine();
            if (line == null) {
                break;
            }
            if (line.isEmpty()) {
                continue;
            }
            StringTokenizer tk = new StringTokenizer(line, " ");
            String x = tk.nextToken();
            String y = tk.nextToken();
            String z = tk.nextToken();
            int xVal = (int) (Double.parseDouble(x) + 0.5) - 1000 * xBaseKm;
            int yVal = (int) (Double.parseDouble(y) + 0.5) - 1000 * yBaseKm;
            int zVal = (int) (Double.parseDouble(z) * 100 + 0.5);
            if (xVal < 0 || xVal >= 1000 || yVal < 0 || yVal >= 1000) {
                throw new IllegalArgumentException("coordinates out of bound: " + line);
            }
            data[xVal + yVal * 1000] = zVal;
        }
    }

    /**
     * Read lidar from a stream in GeoTIFF format (single band, usually 32-bit
     * float, 1000*1000 pixels, north-up), using the built-in {@link SimpleGeoTiff}
     * decoder. Georeferencing is taken from the file name, not from the TIFF tags.
     *
     * @param inputStream the input stream to read from
     */
    public void readGeoTiffData(InputStream inputStream) throws IOException {

        if (dataType == null) {
            throw new RuntimeException("use parseMetadataFromFileName() before reading data");
        }

        SimpleGeoTiff tiff = SimpleGeoTiff.read(inputStream);
        if (tiff.width != 1000 || tiff.height != 1000) {
            throw new IllegalArgumentException("unexpected tiff size: " + tiff.width + "x" + tiff.height);
        }
        data = new int[1000000];
        for (int row = 0; row < 1000; row++) {
            int yVal = 999 - row; // tiff rows run north to south
            for (int x = 0; x < 1000; x++) {
                double z = tiff.values[row * 1000 + x];
                // NO-DATA (typically -9999) and NaN are treated as 0
                data[x + yVal * 1000] = (Double.isNaN(z) || z < -1000.) ? 0 : (int) Math.round(z * 100.);
            }
        }
    }
    /**
     * Write this tile to a stream in a compact format.
     * <br><br>
     * It uses huffman encoding with fixed statistics on the elevation-diffs.
     *
     * @param outStream the stream to write to (expected to be buffered)
     * @see #readCompact(InputStream)
     */
    public void writeCompact(OutputStream outStream) throws IOException {

        BitOutputStream bos = new BitOutputStream(outStream);
        bos.writeUTF(dataType);
        bos.encodeVarBytes(utmZone);
        bos.encodeVarBytes(xBaseKm);
        bos.encodeVarBytes(yBaseKm);
        bos.encodeVarBytes(resolution);

        HuffmanEncoder<Long> encoder = new HuffmanEncoder<Long>() {
            @Override
            protected void encodeObjectToStream(Long lv) throws IOException {
                bos.encodeSignedVarBits( lv, 8);
            }
        };
        for (int pass = 1; pass <= 2; pass++) {
            encoder.init(bos);
            long lastValue = 0L;
            for (int i = 0; i < 1000000; i++) {
                long value = data[i];
                encoder.encodeObject( value - lastValue );
                lastValue = value;
            }
        }
        bos.writeSyncBlock(0L);
    }

    /**
     * Fill this tile from a compact format input stream.
     *
     * @param inStream the stream to read from (expected to be buffered)
     * @see #writeCompact(OutputStream)
     */
    public void readCompact(InputStream inStream) throws IOException {

        BitInputStream bis = new BitInputStream(inStream);
        dataType = bis.readUTF();
        utmZone = (int) bis.decodeVarBytes();
        xBaseKm = (int) bis.decodeVarBytes();
        yBaseKm = (int) bis.decodeVarBytes();
        resolution = (int) bis.decodeVarBytes();

        HuffmanDecoder<Long> decoder = new HuffmanDecoder<Long>() {
            @Override
            protected Long decodeObjectFromStream() throws IOException {
                return bis.decodeSignedVarBits(8);
            }
        };
        decoder.init(bis, 12);
        data = new int[1000000];
        long value = 0L;
        for (int i = 0; i < 1000000; i++) {
            value += decoder.decodeObject();
            data[i] = (int) value;
        }
        if (bis.readSyncBlock() != 0L) {
            throw new IllegalArgumentException("0-sync not found!");
        }
    }
}

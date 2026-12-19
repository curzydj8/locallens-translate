package android.content.res;
import java.io.*;
public class AssetManager {
  public InputStream open(String path) throws IOException {
    // assets 路径映射回项目内源文件（主机回归用桩）
    String root = System.getProperty("locallens.root");
    if (path.startsWith("models/translation/")) {
      String[] p = path.split("/"); // models/translation/{dir}/{file}
      return new FileInputStream(new File(root, "model-assets/translation/"+p[2]+"/"+p[3]));
    }
    throw new IOException("unknown asset "+path);
  }
}

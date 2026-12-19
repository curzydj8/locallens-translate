package test;
import android.content.Context;
import com.locallens.translate.Tokenizer;
import java.util.*;
public class TokenizerHostTest {
  static int pass=0, fail=0;
  static void check(String dir, String text, int[] expectedSrcIds) throws Exception {
    Tokenizer tk = Tokenizer.load(new Context(), "models/translation/"+dir+"/source_pieces.tsv");
    List<Integer> ids = new ArrayList<>();
    if (dir.equals("en-zh")) ids.add(Tokenizer.LANG_TOKEN_CMN_HANS);
    ids.addAll(tk.encodeToModelIds(text));
    ids.add(Tokenizer.EOS);
    boolean ok = ids.size()==expectedSrcIds.length;
    if (ok) for (int i=0;i<ids.size();i++) if (ids.get(i)!=expectedSrcIds[i]) ok=false;
    System.out.println((ok?"PASS ":"FAIL ")+dir+" "+text+" -> "+ids);
    if (ok) pass++; else { fail++; System.out.println("  expected "+Arrays.toString(expectedSrcIds)); }
  }
  public static void main(String[] a) throws Exception {
    check("zh-en","你好，世界。这是一个离线翻译测试。",new int[]{5349,2,907,9,12654,3877,2970,7925,7458,9,0});
    check("zh-en","我明天早上八点去火车站接朋友。",new int[]{103,8455,14022,4115,1005,605,20842,2936,3632,3980,9,0});
    check("zh-en","机器学习正在改变我们的工作方式。",new int[]{7,16183,2886,729,2012,230,558,1045,9,0});
    check("en-zh","Hello, world. This is an offline translation test.",new int[]{5,3828,2,431,6,208,32,59,1122,7159,9716,5896,6,0});
    check("en-zh","Machine learning is changing the way we work.",new int[]{5,54465,5303,32,6750,3,483,107,119,6,0});
    // 解码冒烟：目标词表反查
    Tokenizer tgt = Tokenizer.load(new Context(), "models/translation/en-zh/target_pieces.tsv");
    System.out.println("decode smoke: "+tgt.decode(Arrays.asList(3828,2,431)));
    System.out.println("RESULT pass="+pass+" fail="+fail);
    if (fail>0) System.exit(1);
  }
}

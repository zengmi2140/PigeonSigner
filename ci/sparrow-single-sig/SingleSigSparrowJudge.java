import java.nio.file.*;
import java.lang.reflect.*;
import java.util.*;
public class SingleSigSparrowJudge {
  static final Class<?> P;
  static {try {P=Class.forName("com.sparrowwallet.drongo.psbt.PSBT");}catch(Exception e){throw new RuntimeException(e);}}
  static Object read(byte[] raw)throws Exception{return P.getConstructor(byte[].class,boolean.class).newInstance(raw,false);}
  public static void main(String[] args)throws Exception {
    if(args.length==0){System.out.println("Sparrow 2.5.2 PSBT parser loaded");return;}
    Object original=read(Files.readAllBytes(Path.of(args[0])));
    Object signed=read(Files.readAllBytes(Path.of(args[1])));
    P.getMethod("combine",P).invoke(original,signed);
    P.getMethod("verifySignatures").invoke(original);
    if(!Boolean.TRUE.equals(P.getMethod("isSigned").invoke(original)))throw new AssertionError("not completely signed");
    List<?> inputs=(List<?>)P.getMethod("getPsbtInputs").invoke(signed);
    Object input=inputs.get(0);
    Collection<?> sigs=(Collection<?>)input.getClass().getMethod("getSignatures").invoke(input);
    Object sig=sigs.iterator().next();
    byte[] bytes=(byte[])sig.getClass().getMethod("encodeToBitcoin").invoke(sig);
    byte[] raw=Files.readAllBytes(Path.of(args[1]));
    int at=-1;
    outer:for(int i=0;i<=raw.length-bytes.length;i++){for(int j=0;j<bytes.length;j++)if(raw[i+j]!=bytes[j])continue outer;at=i;break;}
    if(at<0)throw new AssertionError("signature not found");
    raw[at+bytes.length-2]^=1;
    boolean rejected=false;
    try {Object bad=read(Files.readAllBytes(Path.of(args[0])));P.getMethod("combine",P).invoke(bad,read(raw));P.getMethod("verifySignatures").invoke(bad);}catch(InvocationTargetException e){rejected=true;}
    if(!rejected)throw new AssertionError("corrupted signature accepted");
    System.out.println("PASS Sparrow 2.5.2: "+inputs.size()+" signatures independently verified; corrupted signature rejected");
  }
}

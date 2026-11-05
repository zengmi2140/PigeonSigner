import java.nio.file.*;
import java.lang.reflect.*;
import java.util.*;
public class SingleSigAccountJudge {
  public static void main(String[] args)throws Exception {
    Class<?> U=Class.forName("com.sparrowwallet.hummingbird.UR");
    Object ur=U.getConstructor(String.class,byte[].class).newInstance("crypto-account",Files.readAllBytes(Path.of(args[0])));
    Object account=U.getMethod("decodeFromRegistry").invoke(ur);
    Object output=((List<?>)account.getClass().getMethod("getOutputDescriptors").invoke(account)).get(0);
    Object hd=output.getClass().getMethod("getHdKey").invoke(output);
    Object origin=hd.getClass().getMethod("getOrigin").invoke(hd);
    Properties expected=new Properties();
    try(java.io.InputStream in=Files.newInputStream(Path.of(args[1]))){expected.load(in);}
    if(!expected.getProperty("scripts").equals(output.getClass().getMethod("getScriptExpressions").invoke(output).toString()))throw new AssertionError("wrong scripts");
    if(!expected.getProperty("path").equals(origin.getClass().getMethod("getPath").invoke(origin)))throw new AssertionError("wrong origin");
    if(((Number)origin.getClass().getMethod("getDepth").invoke(origin)).intValue()!=3)throw new AssertionError("wrong depth");
    for(String[] pair:new String[][]{{"key","getKey"},{"chain","getChainCode"},{"parent","getParentFingerprint"}}){
      byte[] value=(byte[])hd.getClass().getMethod(pair[1]).invoke(hd);
      if(!expected.getProperty(pair[0]).equals(java.util.HexFormat.of().formatHex(value)))throw new AssertionError("wrong "+pair[0]);
    }
    System.out.println("Sparrow account: "+output.getClass().getMethod("getScriptExpressions").invoke(output));
    System.out.println("Sparrow origin: "+origin.getClass().getMethod("getPath").invoke(origin));
    System.out.println("Sparrow depth: "+origin.getClass().getMethod("getDepth").invoke(origin));
  }
}

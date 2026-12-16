import com.remotemate.*;
import java.io.File;

/** Pairs with the fake Fire TV (fakefiretv.py): Allow prompt, then buttons, long press, apps, typing, voice search. */
public class FireTvTest {
  public static void main(String[] a) throws Exception {
    boolean deny = a.length > 0 && a[0].equals("deny");
    File kf = new File("firetv-key.p12"); if (!deny) kf.delete();
    TvDriver.Listener L = new TvDriver.Listener() {
      public void onState(String s, String d) { System.out.println("STATE " + s + " " + d); }
      public void onVolume(int l, int m, boolean mu) { }
      public void onTextField(boolean s, String l) { }
      public void onPower(boolean on) { }
    };
    if (deny) {
      FireTvDriver d = new FireTvDriver(new File("other-key.p12"), "Test phone");
      new File("other-key.p12").delete();
      try { d.pairStart("127.0.0.1", "x"); System.out.println("DENIED FIRE TV ACCEPTED?!"); }
      catch (Exception e) { System.out.println("denied message: " + e.getMessage()); }
      System.exit(0);
    }
    System.out.println("PROBE " + Ssdp.probe("127.0.0.1"));
    FireTvDriver p = new FireTvDriver(kf, "Test phone");
    System.out.println("brand=" + p.brand() + " pairing=" + p.pairing() + " buttons=" + p.supportedNames().size());
    long t0 = System.currentTimeMillis();
    p.pairStart("127.0.0.1", "Test phone");
    System.out.println("paired after Allow (" + (System.currentTimeMillis() - t0) / 100 / 10.0 + " s)");
    // a new driver reconnects without asking again
    FireTvDriver d = new FireTvDriver(kf, "Test phone"); d.setListener(L);
    d.setHost("127.0.0.1"); d.connect();
    for (int i = 0; i < 40 && !d.state().equals("connected"); i++) Thread.sleep(100);
    System.out.println("state " + d.state());
    d.press(Button.HOME, Button.SHORT);
    Thread.sleep(300);
    for (int i = 0; i < 4; i++) d.press(Button.RIGHT, Button.SHORT);   // quick presses go in one command
    Thread.sleep(300);
    d.press(Button.OK, Button.START_LONG); d.press(Button.OK, Button.END_LONG);
    d.press(Button.VOL_UP, Button.SHORT); Thread.sleep(200);
    d.press(Button.SETTINGS, Button.SHORT);
    System.out.println("supports HDMI1=" + d.supports(Button.HDMI1));
    d.press(Button.HDMI1, Button.SHORT); // nothing sent
    d.launch("com.netflix.ninja");
    d.launch("bad; rm -rf /"); // refused
    d.text("bluey's cafe");
    d.search("bluey season 3");
    for (TvDriver.App x : d.apps()) System.out.println("APP " + x.name + " = " + x.ref);
    Thread.sleep(800);
    System.exit(0);
  }
}

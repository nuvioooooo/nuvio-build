# dub-addon — Türkçe dublaj + senkron eklentisi

> Bu depo Nuvio'nun fork'u olmak zorunda değil: iş akışı Nuvio'nun kodunu kendisi çeker. Depo **public** olmalı (APK uygulama içinden indirilir).

Nuvio'nun kaynak koduna **elle dosya kopyalamadan**, otomatik uygulanan eklenti paketi.
Nuvio güncellenince GitHub Actions yeni kodu alır, eklentiyi üstüne uygular, APK derler ve bu depoda
**Release** olarak yayınlar. Uygulamadaki *Güncelleme* ekranı bu release'e bakar.

```
Nuvio (NuvioMedia/NuvioTV) ──► [her gün 03:17 UTC] ──► son kod + dub-addon uygula ──► imzalı APK
                                                                                        │
                                          uygulama içi güncelleme  ◄── Release (bu depo)
```

## Klasörler
| Yol | İçerik |
|---|---|
| `overlay/` | Tamamen **yeni** dosyalar (`core/dub/*`, `DubAudioRows`, `StreamSidecarAudio`, `PlayerRuntimeControllerDub*` …). Dublaj mantığının neredeyse tamamı burada; upstream'de olmadığı için çakışmaz. |
| `append/` | Upstream sınıflarının **sonuna eklenen** üyeler (`PlayerRuntimeController`, `PlayerMediaSourceFactory`). Dosyanın son `}` karakteri değişmediği sürece çakışmaz. |
| `scripts/apply-hooks.py` | Upstream dosyalarına dokunan birkaç **tek satırlık kanca** + sınıf sonuna ekleme. Her kanca fonksiyon/sınıf adıyla kapsamlanır, satır numarasına bağlı değildir. |
| `apply.sh` | overlay + kancalar + güncelleyiciyi bu depoya yönlendirme + sürüm numarası |
| `scripts/make-keystore.sh` | Sabit imza anahtarı üretir |
| `UPSTREAM_BASE` | Eklentinin son doğrulandığı Nuvio commit'i (bilgi amaçlı) |

.github/workflows/dub-sync-release.yml` hepsini çalıştıran iş akışıdır.

## Bir kere yapılacak kurulum
1. **İmza anahtarı:** `dub-addon/scripts/make-keystore.sh` çalıştır (Java gerekir). Çıkan 4 değeri
   *Settings → Secrets and variables → Actions* altına **Secret** olarak ekle:
   `DUB_KEYSTORE_BASE64`, `DUB_KEY_ALIAS`, `DUB_KEY_PASSWORD`, `DUB_STORE_PASSWORD`.
   `.jks` dosyasını yedekle. Her derlemede **aynı** anahtar kullanılmalı; yoksa Android güncellemeyi reddeder.
2. **API anahtarları:** Eski `giriş için gerekli.txt` içindeki 7 değerin hepsini Secret olarak ekle: `LOCAL_PROPERTIES_BASE64`, `SUPABASE_URL`, `SUPABASE_ANON_KEY`, `AVATAR_PUBLIC_BASE_URL`, `TMDB_API_KEY`, `SIMKL_CLIENT_ID`, `MDBLIST_CLIENT_ID`.
   Not: o dosyadaki anahtarları **depoya commit'leme**, sadece Secret olarak sakla.
3. **Actions'ı aç:** Fork'larda zamanlanmış iş akışları kapalı gelir. *Actions* sekmesinden etkinleştir,
   upstream'den gelen gereksiz iş akışlarını (stale/triage) istersen kapat.
4. **İlk sürümü başlat:** Actions → *Dublaj eklentili APK* → **Run workflow**. Bittiğinde Release'te APK görünür.
5. **Telefona/TV'ye bir kez elle kur.** İmza anahtarı farklı olduğu için daha önce kurduğun test sürümünü
   önce kaldırman gerekebilir. Bundan sonrası uygulama içinden güncellenir.

## Otomatik arama ve otomatik senkron anahtarları
Oynatıcıda **Ses** menüsünde iki satırın sağında birer anahtar (Açık/Kapalı) vardır:

| Satır | Satıra basınca | Anahtar |
|---|---|---|
| Türkçe dublaj ara | Dublajı hemen arar | Video açılınca dublajın kendiliğinden aranması (varsayılan **Açık**) |
| Dublajı otomatik senkronla | Seçili dublajı hemen ölçer | Dublaj eklenince senkronun kendiliğinden ölçülmesi (varsayılan **Kapalı**) |

Seçim cihazda saklanır (`nuvio_dub` / `auto_search_enabled`, `auto_sync_enabled`) ve sen değiştirene kadar
videolar, uygulamanın yeniden başlatılması ve güncellemeler arasında aynı kalır. Kumandada: satırda **Tamam** işlemi
çalıştırır, **Sağ** tuşu anahtara geçer, anahtarda **Tamam** açıp kapatır. Anahtar yalnızca sonraki videoları etkiler.
Uzak listedeki `autoSearch: false` ayarı hâlâ geçerlidir; otomatik aramanın çalışması için ikisi de açık olmalı.

## Altyazı gecikmesi = ses gecikmesi
Dublaj senkronu uygulandığında (elle ölçüm, otomatik ölçüm, **kayıtlı sonuç** ya da tarifteki sabit gecikme) altyazı gecikmesi de
ses gecikmesiyle **aynı değere** (aynı sayı, aynı işaret) çekilir: ses -2300 ms ise altyazı da -2300 ms olur. Video kapatılıp açılınca
kayıtlı senkron yeniden devreye girdiğinde altyazı da yeniden aynı değere gelir. Orijinal sese dönersen altyazının önceki gecikmesi geri gelir (arada elle değiştirdiysen dokunulmaz), dublaja dönünce yeniden eşitlenir.
Altyazı değeri ayrıca saklanmaz; sonraki oturumda
dublajın kayıtlı gecikmesinden yeniden hesaplanır. Sonradan altyazıyı elle değiştirirsen o değer geçerli kalır, bir sonraki senkrona kadar.
Kod: `mirrorAudioDelayToSubtitle()` (`PlayerRuntimeControllerDubSync.kt`). Dublajın dilindeki gömülü altyazılar zaten dublaj
kaymasını Nuvio'nun kendi mantığıyla alır; çift sayılmasın diye o kısım düşülür. Kapatmak için `applyMeasuredDubDelay` ve
`applyDubAudioDelay` içindeki `mirrorAudioDelayToSubtitle()` çağrılarını silmek yeter.

## Senkron karar sırası: önce ses, altyazı yalnızca yedek
Ölçüm bir **kademe**dir; iki yöntem oy birliğiyle değil, sırayla denenir (`DubSyncAnalyzer.analyze`):

1. **Ses (müzik/efekt)** — kesin sonuç verirse hemen uygulanır ve **altyazıya hiç bakılmaz**. Ses sonucu ile altyazı sonucu
   birbirinden çok farklı olsa bile (eskiden "yöntemler birbiriyle çelişiyor" diye çöpe atılırdı) artık **ses kazanır**.
2. Ses kesin değilse, pencere başına tepe noktalarına doğru uydurulur (sabit doğru → sonuç, eğimli doğru → hız farkı/*Drift*).
3. **Gömülü altyazı** — yalnızca ses 1. ve 2. adımda sonuç vermediyse devreye girer. Aynı pencereler kullanılır (altyazı
   cue'ları pencereyle birlikte zaten okunmuştu), yeniden indirme yoktur. Sonuç yaklaşık (±150 ms) sayılır; ses kısmen
   okunuyorsa ve altyazı değerinin ±300 ms çevresinde net bir tepe gösteriyorsa `gömülü altyazı + müzik/efekt` olarak inceltilir.
4. Altyazıda da sabit/eğimli doğru aranır; hiçbiri yoksa "elle ayarlayın".

**Denetleyici döngüsü** (`PlayerRuntimeControllerDubSync.kt`): pencereler okunurken her turda yalnızca ses analiz edilir
(`subtitleFallback = false`). Tüm pencereler bitip ses sonuç vermediyse aynı pencerelerle altyazı denenir. Ses bulunur bulunmaz
döngü durur; eski "altyazı sonucunu inceltmek için ek pencere" (`canRefine`) kaldırıldı.

**TrueHD/DTS-HD gibi çözülemeyen orijinal ses:** ilk 2 pencerede hiçbir pencerede orijinal ses çözülemediyse ve videoda
gömülü altyazı varsa ses aşaması atlanır (`skipAudio`), doğrudan altyazıyla ölçülür (Logcat `DubSync`:
`skipping the audio stage`). Gömülü altyazı da yoksa ölçüm güvenilmez der.

**Toast** hangi kademenin çalıştığını gösterir: `[müzik/efekt, 24 sn]`, `[gömülü altyazı – ses yetersizdi, 31 sn]`,
`[gömülü altyazı + müzik/efekt, 31 sn]`.

**Bilinen bedel:** ses kesin sonuç vermezse altyazıya geçmeden önce tüm pencereler (en çok 25) okunur; eskiden altyazı
3. pencerede sonuç verirse ölçüm orada biterdi. Ses tek başına karar verdiği için eşikler (`minPsr`, destek oranı) eskisi
gibi sıkı tutuldu; altyazı artık yanlış bir ses tepesini yakalayan ikinci bir kontrol değildir.

**Birim test:** `overlay/app/src/test/java/com/nuvio/tv/core/dub/DubSyncAnalyzerTest.kt` (JVM, JUnit4, sentetik ve deterministik
pencereler). Senaryolar: ses kesin + altyazı çelişiyor → ses kazanır; ikisi uyuşuyor; orijinal ses çözülemiyor → altyazı;
ses yetersiz → altyazı yalnızca yedek (`subtitleFallback = false` iken sonuç yok); hiçbir şey okunamıyor → güvenilmez.
Çalıştırmak için Nuvio klasöründe `./gradlew :app:testFullDebugUnitTest --tests "*DubSyncAnalyzerTest"` (görev adı
flavor'a göre değişebilir).

## Ölçüm planı: pencere modu ve blok modu
Mantık PC betiği `dub_sync.py` ile aynıdır (`DubSyncPlan.kt`, Android'siz ve birim testli).

**Pencere modu** (30 dk'dan kısa filmler, ya da blok modu sonuç vermezse):
- Filmin %10–%88 aralığından en çok **25** pencere, her biri **30 sn**. Pencereler uçlardan başlayıp aralıkları doldurur
  (en erken ve en geç pencere ilk sıradadır), böylece hız farkı erken fark edilir.
- **Erken durma:** en az 6 pencere okunmuş, pencereler filmin hem ilk hem son bölümünden gelmiş ve üst üste 3 analiz aynı
  sonucu (±60 ms) vermişse durulur. Eğimli sonuçta (*Drift*) aynı kural başta ve sonda hesaplanan kaymaya ±200 ms ile uygulanır.
- Altyazı yalnızca yedektir (yukarıdaki karar sırası aynen geçerli). Pencerelerin korelasyon eğrileri bir kez hesaplanıp
  saklanır (`CurveCache`), yeni pencere gelince baştan hesaplanmaz.
- Eğri ortalaması tek bir sabit kayma gösterse bile pencerelerin çoğu (en az %40) bir eğim doğrusunda duruyorsa sonuç
  *Drift* sayılır; tek bir gecikme filmin yalnızca bir yerinde doğru olurdu.

**Blok modu** (**30 dk ve daha uzun** filmler, varsayılan):
- Film 16 eşit dilime bölünür, her dilimin ortasından **2 dk**'lık bir blok okunur; 4 blok aynı anda okunur.
- Her blok kendi kaymasını verir (güvenilir sayılması için z ≥ 6). Hepsi ±80 ms içinde aynıysa **sabit kayma**;
  ±150 ms içinde düz bir doğruya oturuyorsa **Drift**; 12+ blok varsa tek bir aykırı blok atılabilir; hiçbiri değilse
  **atlama** (`Result.Jump`, kurgu/logo farkı): hiçbir şey uygulanmaz, bloklar mesajda listelenir.
- Okunamayan ya da zayıf blok aynı dilimin başka yerinden (bir blok sonrası, bir blok öncesi) yeniden denenir.
- Blok modu yalnızca sesle çalışır. Orijinal ses çözülemiyorsa ya da güvenilir blok yoksa pencere moduna (altyazı yedeğiyle) geçilir.
- Hız farkı kontrolü blokta da vardır: ilk blok tek başına okunur, dublajın süresiyle karşılaştırılır, bilinen oran
  tutarsa kalan bloklar okunmaz.

**Bedel:** pencere 15 sn'den 30 sn'e, pencere sayısı 8'den 25'e çıktı; blok modunda toplam 16 × 2 dk = 32 dk film okunur
(4K remux'te bu GB'larca veri demektir). Değerler `DubSyncPlan` içindeki sabitlerdir (`WINDOW_MS`, `MAX_WINDOWS`,
`BLOCK_MS`, `BLOCK_COUNT`, `BLOCK_PARALLEL`, `BLOCK_MIN_VIDEO_MS`); zayıf cihazlarda/ağlarda düşürmek için tek yer burası.

## Senkron arama aralığı
Otomatik ölçüm önce dublajın orijinalden **±15 saniyeye kadar** kaymış olmasını arar. Bunun için her
pencerede dublaj sesi, orijinalden 15 sn önce başlayıp 15 sn sonra biten bir parça olarak okunur (30 sn'lik pencerede
toplam 60 sn); orijinal taraf (ağır olan) pencere/blok uzunluğunda kalır. Dublaj küçük bir ses dosyası olduğundan ek maliyet azdır.

**Geniş arama (±60 sn):** ±15 sn içinde sonuç çıkmazsa (*Unreliable* ya da *Jump*) ölçüm bir kez **±60 sn** ile tekrarlanır
(`DubSyncAnalyzer.WIDE_MAX_LAG`; dublaj tarafı 150 sn'lik parça olarak okunur). 25 fps kaynaklı dublajda kayma baştan 15 sn'yi
aşabileceği için, süre karşılaştırması bilinen bir hız oranı verdiğinde dublaj uzatıldıktan sonraki ölçümler de baştan ±60 sn ile yapılır.
Geniş arama da sonuç vermezse ve iki süre farklıysa ama bilinen bir oranla örtüşmüyorsa, bilinen dört hız çifti (23.976/25, 24/25,
25/23.976, 25/24) sırayla **dublajı yalnızca okuyarak** denenir (oynatıcıya dokunulmaz; kısa dublaj için yavaşlatma oranları önce).
Bu tahmin yalnızca menüden elle çalıştırılan senkronda yapılır; otomatik mod tahmin üzerine bir şey değiştirmez.
Sonuç veren ilk çift gerçekten uygulanır ve kalan kayma yeniden ölçülür.
Kayma sabit değilse (25 ↔ 23.976 fps gibi hız farkı) ölçüm yine güvenilir değil der.

## Hız farkı (kayma sabit değilse)
Dublaj videodan farklı hızdaysa (ör. 25 fps PAL kaynaklı dublaj, 23.976 fps video: dublaj %4,1 kısa) kayma film boyunca
büyür ve tek bir gecikmeyle düzelmez. Eklenti bunu iki yolla ayırt eder:
- **Küçük hız farkı** (24 ↔ 23.976 gibi, yaklaşık %0,1): her pencerenin kendi kayması bulunup konuma göre bir doğru
  uydurulur. Doğru eğimliyse "Kayma sabit değil" denir ve gecikme **şu anki konuma göre** ayarlanır (yalnızca menüden elle
  çalıştırınca; otomatik modda dokunulmaz). İlerledikçe yeniden senkronlamak gerekir. Doğru düzse (diğer pencereler
  gürültüymüş), normal sonuç olarak uygulanır.
- **Büyük hız farkı** (PAL %4,1 gibi): kayma ±15 sn aralığının çok dışına çıkar, ölçüm başarısız olur (geniş aramaya yukarıya bakın). Bu durumda dublajın ve
  videonun süreleri ayrıca okunur. Fark **bilinen bir hız değişimiyle** (23.976 ↔ 25 ya da 24 ↔ 25 fps) örtüşüyorsa dublaj
  otomatik olarak yavaşlatılır (ya da hızlandırılır) ve geriye kalan sabit kayma yeniden ölçülür (aşağıya bakın).
  Örtüşmüyorsa (farklı kurgu, fazladan bölüm olabilir) hiçbir şey uygulanmaz; yalnızca fark mesajda gösterilir.

## Dublajı yavaşlatma / hızlandırma (zaman uzatma)
Uzatmadan sonra hâlâ eğim kalırsa oran ölçülen eğimle **en çok 3 kez** inceltilir; her seferinde bilinen bir oran
(23.976/25, 24/25, …) 0,0003 içindeyse tam o orana yapıştırılır (`DubSpeed.snapRatio`), ölçüm gürültüsü oran olmaz.
Aynı oran iki kez denenmez. 24 ↔ 23.976 (%0,1) farkı oynatıcıda uzatılamayacak kadar küçüktür (Sonic %1'in altında kapanır);
o fark yalnızca "kayma sabit değil" olarak bildirilir.

Yalnızca menüden elle çalıştırılan senkronda (otomatik mod tahmin üzerine bir şey değiştirmez) ve süre oranı bilinen bir hız
farkıyla örtüşünce devreye girer. Üç parça birlikte çalışır:
- `DubStretchMediaSource`: dublaj kaynağının zaman çizgisini film zamanına çevirir (dublaj zamanı = film zamanı × oran).
  Sarma (seek) doğru dublaj konumuna düşer, birleşik süre filmin süresi olur. Dublajın ses biçimini `DubStretchTag` ile işaretler.
- `DubStretchAudioSink`: işaretli sesi oranın tersiyle, perdeyi koruyarak (Media3 `SonicAudioProcessor`) uzatır. Gerçek ses
  çıkışına yalnızca film uzunluğunda ses girer; saat ve video bozulmaz. Başka hiçbir ses etkilenmez. Yalnızca 16-bit PCM
  uzatılır; AC-3/E-AC-3 dublaj bu durumda geçişle değil PCM'e çözülerek çalınır.
- `DubSpeed.knownRatio`: oranı yalnızca bilinen hız çiftlerinden birine uyuyorsa verir.

Oran video + dublaj çifti için cihazda hatırlanır (`dub_stretch_memory`); sonraki açılışta dublaj baştan uzatılmış gelir.
Uzatılmış dublajın ölçümünde dublaj penceresi kendi zamanında okunur ve film zaman ızgarasına yeniden örneklenir
(`DubStretch.toFilmTime`), böylece analiz kodu değişmeden çalışır.

Bağlantı noktaları: `createMediaSource` sarmalayıcısı (`mergeDubAudios`) ve `PlayerRuntimeControllerInitialization` içindeki tek satırlık ses çıkışı kancası. Upstream bunları değiştirirse `apply-hooks.py` net bir hatayla durur.

**Senkron süresi.** Hız farkı artık ilk pencerede anlaşılır: dublajın süresi (küçük bir başlık okuması, ilk pencereyle paralel)
ile ilk pencerenin zaten bildiği video süresi karşılaştırılır; bilinen bir oranla örtüşüyorsa kalan pencereler hiç okunmaz,
dublaj uzatılıp kalan kayma ölçülür. Ek video açılışı ya da ek indirme yoktur. Uzatmadan sonra ölçüm güvenilmezse uzatma
geri alınır. Sarmada `MergingMediaPeriod`'un istediği tam konum eşitliği `DubStretchMediaSource` içinde korunur.

Sorun giderme (Logcat `DubStretch`): `dub format tagged` satırı var ama `stretching dub` yoksa etiket ses çıkışına ulaşmıyor
(ör. FFmpeg çözücüsü); `foreign customData` satırı bunu gösterir.

Kapsam dışı: yalnızca ExoPlayer'da çalışır; oran elle girilemez; hatırlanan oran sonraki açılışlarda da uygulanır.

## Film süresine en yakın 2 dublaj
Bulunan dublajlardan yalnızca **film süresine en yakın ilk ikisi** oynatıcıya verilir; en yakın olan 1. sıradadır ve otomatik seçilir.
- Dublajın süresi, ses akışının (HLS) küçük oynatma listesindeki `#EXTINF` değerlerinin toplamından okunur (`DubHls.durationMs`); ayrı bir ses indirmesi ya da ek oynatıcı açılışı yoktur. Okunamayan (süresi bilinmeyen) kaynaklar süresi bilinenlerden sonra, dosyadaki sırayla gelir.
- Film süresi aramayı ya da sayfa eşleştirmeyi **etkilemez**; yalnızca bulunanları sıralamak için kullanılır (`DubRequest.filmDurationMs`). Süre bilinmiyorsa dosyadaki ilk iki kaynak kalır.
- Sayı `DubSourceManager.MAX_DUBS` sabitindedir. Süre farkı Logcat'te `DubSource` etiketiyle yazılır (`diff=…ms -> kept #1`).
- Not: 25 fps PAL hızındaki dublaj (film %4,1 uzun/kısa) süre olarak uzak görünür; daha yakın iki kaynak varsa elenir.

## Nasıl güncellenir?
- Her gün otomatik kontrol edilir. İş akışı Nuvio'nun **en son yayınlanan sürümüne** (Releases) bakar.
  Nuvio yeni bir sürüm yayınlamadıysa ve `dub-addon/` değişmediyse derleme atlanır. Ara commit'ler yeni APK üretmez.
- Sürüm adı: Nuvio `1.1.0-beta.9` ise bu depo `1.1.0-beta.9.dub.1`, `.dub.2` … üretir. Nuvio `beta.10`'a geçince
  `1.1.0-beta.10.dub.1` çıkar ve uygulama içinde güncelleme bildirimi görünür.
- Elle tetiklemek için *Run workflow* (isteğe bağlı *force*).
- GitHub, 60 gün hareketsiz public depolarda zamanlanmış iş akışlarını kapatır. İş akışı ayda bir `keepalive` dalına
  boş bir commit atarak bunu önlemeye çalışır (ana dal geçmişine karışmaz). Yine de Actions sekmesinde iş akışı
  "disabled" görünürse elle yeniden etkinleştir.

## Çakışma olursa
Nuvio, kancaların bağlandığı fonksiyonu/satırı değiştirirse iş akışı **durur, APK yayınlamaz** ve bir issue açar
(eski APK çalışmaya devam eder). Log'da hangi kancanın yerleşmediği açıkça yazar:
```
::error::kanca YERLEŞMEDİ  PlayerRuntimeControllerStreams  -> streamSubtitles = stream.subtitles: 0 eşleşme (1 bekleniyordu)
```
Düzeltmek için:
```bash
git clone https://github.com/NuvioMedia/NuvioTV nuvio && cd nuvio
/yol/bu-depo/dub-addon/apply.sh .      # hangi kanca tutmuyor gösterir
# scripts/apply-hooks.py içinde o kancanın (hook_*) desenini yeni koda göre güncelle
```
Kancalar tek satırlıktır; çoğu zaman yalnızca bir regex'i ya da eklenen satırdaki bir ismi düzeltmek yeter.
Derleme hatası olursa (ör. upstream bir alanı yeniden adlandırdı) genelde overlay/append içindeki isim düzeltilir.
Bu işi Claude'a da verebilirsin: log'daki hata satırı ve upstream commit'i yeterli.

**Erken uyarı:** `.github/workflows/dub-precheck.yml` her gün Nuvio'nun `main` dalına karşı kancaları dener;
uyumsuzluk varsa Nuvio yeni sürüm yayınlamadan önce issue açar.

## Eklenti nasıl bağlanıyor? (kısa mimari)
- **Veri taşıma:** `Stream`/`LocalScraperResult` sınıflarına alan eklenmez. Eklenti çalıştırıcısı bulduğu dublajları
  oynatma URL'siyle `StreamSidecarAudio` kayıt defterine yazar (1 kanca), oynatıcı aynı URL'yle okur.
- **Oynatıcı durumu:** `streamExternalAudios` ve iş (job) alanları `append/PlayerRuntimeController.members.txt` ile sınıfın
  sonuna eklenir. Alan değişince `mediaSourceFactory.dubExternalAudios` da güncellenir; bu yüzden `createMediaSource`
  çağrılarına argüman eklemek gerekmez.
- **Kaynak birleştirme:** `apply-hooks.py`, upstream'in `createMediaSource(...)` imzasını okuyup onu `createBaseMediaSource`
  olarak yeniden adlandırır ve **aynı imzayla** bir sarmalayıcı üretir (dublajı `MergingMediaSource` ile ekler).
  Upstream yeni parametre eklese de sarmalayıcı onu otomatik taşır.
- **Menü:** `AudioSelectionOverlay` içinde 2 satır (`DubAudioRows`), olaylar `DubUi` köprüsüyle doğrudan controller'a gider.
- **Kalan kancalar:** motor seçimi, ilk `STATE_READY`, ses çıkışı sarmalayıcısı, `applyStreamMetadata`, ses parçası etiketi.

## Sınırlar (bilmen gerekenler)
- Güncelleme "kod birleştirme" değil **APK yenileme**dir: derleme GitHub'da olur, uygulama sadece hazır APK'yı indirir.
- Yamalar derlenip sınanmadan yayınlanmaz ama dublaj davranışını otomatik test eden bir test yok;
  Nuvio büyük bir oynatıcı yeniden yazımı yaparsa eklenti çalışmayabilir (derleme hatası olarak görürsün).
- `dublaj_kaynaklari.json` ayrı `nuvioooooo/dub` deposundan çekilir (adres `core/dub/DubSourceManager.kt` içinde). Site değişince orayı güncellemek yeter, APK gerekmez.

## Niewydane

- Nowy ekran Start: folder z zakładkami nośników i mapą zajętości, której legenda otwiera kategorie; wyszukiwanie w całej pamięci od razu na górze.
- Miejsca, zdjęcia i ostatnie pliki mieszczą się na szerokości ekranu, bez przewijania w bok; na tablecie układ ma dwie kolumny.
- Poprawka: karta pamięci na ekranie Start znowu pokazuje nazwę nośnika i wolne miejsce.

## 1.1.0

- Synchronizacja: folder, którego nie da się odczytać (FTP, pamięć USB, chmura), jest błędem, a nie pustym folderem – pliki po drugiej stronie nie są już przez to usuwane.
- „Zastąp”: poprzednia wersja znika dopiero po pełnym zapisaniu nowej, a gdy kosz jest włączony i obsługuje dany nośnik, trafia do kosza. Zastąpienie pliku nim samym (ten sam folder dodany jako dwa źródła) niczego nie usuwa.
- Edytor tekstu zachowuje kodowanie pliku (np. Windows-1250), a przy nieudanym zapisie nie zamyka się i nie gubi tekstu.
- SFTP: znaki „*”, „?” i „\” w nazwach są traktowane dosłownie – usunięcie pliku „*” nie kasuje pozostałych plików w folderze.
- Serwery: aplikacja pokazuje odcisk nieznanego klucza SFTP lub własnego certyfikatu FTPS/WebDAV i nie wysyła hasła, dopóki go nie potwierdzisz. Zmiana klucza jest zgłaszana osobno.
- SFTP z kluczem SSH, podpisywanie pakietów SMB, działający WebDAV po HTTP i edycja zapisanego serwera bez usuwania go.
- Miniatury i podgląd zdjęć oraz odtwarzanie filmów prosto z NAS i serwerów.
- Transfery: kolejka, wznawianie pobierania po zerwaniu połączenia, opcjonalne sprawdzanie kopii SHA-256, kontrola wolnego miejsca; na serwerze nie zostają ucięte pliki. Daty plików są zachowywane na SMB, SFTP i FTP.
- Synchronizacja w tle domyślnie tylko przez Wi-Fi (także w istniejących parach – można wyłączyć), opcjonalnie tylko podczas ładowania.
- Kosz działa też na kartach SD, znosi uszkodzenie listy i może opróżniać się sam (domyślnie wyłączone).
- Archiwa: RAR 5, rozpakowywanie wybranych plików, ochrona przed archiwami zapełniającymi pamięć.
- Masowa zmiana nazw: zamiana nazw między plikami, cofanie i powrót do poprzednich nazw po błędzie.
- Wyszukiwanie w treści plików, według daty i rozmiaru.
- Serwer Wi-Fi: kod QR, działanie w tle z powiadomieniem, automatyczne wyłączenie po 15 minutach bez użycia, dłuższy klucz i blokada zgadywania; przerwane przesyłanie nie zostawia uciętego pliku.
- Prywatność: opcja usuwania lokalizacji z udostępnianych zdjęć, blokada zasłania także okna dialogowe i podgląd w ostatnich aplikacjach, wyłączenie blokady wymaga potwierdzenia, a inne aplikacje nie mogą wskazać plików z folderu prywatnego.
- Szyfrowana kopia zapasowa ustawień, serwerów, par synchronizacji i folderu prywatnego.

## 1.0.12

- Zaznaczanie: przytrzymany element zostaje zaznaczony po zdjęciu palca, a kolejne dotknięcia dokładają lub zdejmują pojedyncze elementy – można zaznaczyć np. 5. i 10. bez przeciągania.

## 1.0.11

- Obok „Postaw kawę” jest teraz także link PayPal do wsparcia rozwoju.

## 1.0.10

- Ikona aplikacji bez tła: na ekranie głównym widać sam kolorowy emblemat, spójnie z trybem „Bez tła” w OpenDesktop.

## 1.0.9

- Poprawka budowania: wersja 1.0.8 nie powstała (błąd kompilacji w CI) – jej zmiany wchodzą w tę wersję.
- Zgłaszanie błędów i sugestii: nowa pozycja „Zgłoś błąd lub sugestię” – opis trafia prosto do autora przez redzikowski.com, e-mail jest opcjonalny.
- Po nieoczekiwanym zamknięciu aplikacja przy następnym uruchomieniu proponuje wysłanie raportu o błędzie – tylko za zgodą użytkownika.

## 1.0.8

- „Otwórz za pomocą”, „Udostępnij” (zapis w wybranym folderze) i wybieranie plików dla innych aplikacji.
- Cofanie zmiany nazwy, przeniesienia, kopiowania i usunięcia do kosza przez kilka sekund.
- SFTP, FTP/FTPS i WebDAV (np. Nextcloud).
- Przesyłanie plików przez Wi-Fi z przeglądarki komputera.
- Archiwa 7z, RAR (do wersji 4), TAR, GZ, BZ2, XZ oraz ZIP z hasłem AES-256.
- Blokada aplikacji (odcisk palca, twarz, PIN) i folder prywatny.
- Wyszukiwanie duplikatów, porządki i menedżer aplikacji z kopią APK.
- Wersja angielska interfejsu.
- Wyśrodkowane parametry EXIF w przeglądarce zdjęć.

## 1.0.7

- Bez żadnych wzmianek o GitHubie w aplikacji: nowy adres serwera aktualizacji, komunikaty błędów bez nazw zewnętrznych serwerów.

## 1.0.6

- Komunikat o nowej wersji bez listy zmian, linków i informacji, skąd pobierana jest aktualizacja.

## 1.0.3

## 1.0.5

- Dopasowane kolorystycznie tła ikon aplikacji i spójne zasoby graficzne.

- Nowa strona aplikacji z opisem funkcji.
- Jednolita informacja o autorze (Adam Rędzikowski · redzikowski.com) i przycisk „Postaw kawę”.
- Usunięte odnośniki do repozytorium z interfejsu.

## 0.3.2 — Transparent application icon

- Use the transparent application mark in launcher, splash and existing branding surfaces.
- Preserve alpha in legacy and adaptive Android icons; refresh themed icon resources.

# Zmiany

## 1.0.2

- Pobieranie plików z NAS (otwieranie i udostępnianie) można anulować; widać postęp, rozmiar i prędkość, a przerwane pobieranie nie zostawia niepełnego pliku.
- Przytrzymanie ikony lub miniatury pliku znowu zaznacza element (wcześniej zaznaczenie przełączało się dwa razy).

## 1.0.1

- Ścieżka pod kartami wyśrodkowana, z bieżącym folderem pogrubionym na końcu.
- Liczba elementów i rozmiar w prawym dolnym rogu.
- Ciaśniejszy interfejs: niższe paski, mniejsze odstępy.
- Na tablecie pasek boczny można schować; wersja przy nazwie aplikacji.
- Synchronizacja: otwieranie folderu pary na telefonie i na dysku, także obu naraz.
- Usunięty tryb na żywo.

## 1.0.0

- Pierwsze stabilne wydanie. Od teraz wersje numerowane semantycznie (X.Y.Z), wydanie powstaje z tagu.
- Płynna gęstość widoku plików szczypaniem – od zwartej listy bez ikon po duże kafelki.
- Tło okna zgodne z motywem jasnym i ciemnym.

## 0.4.0

- **Synchronizacja folderów** telefonu z NAS, kartą SD, USB lub innym folderem: dwukierunkowa albo jednokierunkowa (kopia zapasowa).
  - Porównanie trójstronne ze stanem z ostatniej synchronizacji: wiadomo, która strona coś zmieniła, a usunięcie da się odróżnić od nowego pliku.
  - Konflikty: pytaj, zachowaj obie wersje (`nazwa (konflikt – telefon …)`), nowsza wygrywa, telefon wygrywa albo dysk wygrywa. Konflikt plik ↔ folder nie traci danych. Panel konfliktów pokazuje obie wersje obok siebie.
  - Gdy dysk jest niedostępny, pliki na telefonie działają normalnie, a karta pary pokazuje, ile zmian czeka na wysłanie. Po powrocie do sieci, przy otwarciu aplikacji i w tle co ~15 min zmiany są wysyłane; podsumowanie trafia do powiadomienia i na pulpit.
  - Zapis atomowy (plik tymczasowy → podmiana), sprawdzanie, czy plik nie zmienił się w trakcie, kosz dla plików z telefonu nadpisanych lub usuniętych przez synchronizację, wznawianie przerwanego przebiegu.
  - Zabezpieczenia: synchronizacja zatrzymuje się, gdy folder nagle jest pusty albo miałaby usunąć dużą część plików, i czeka na potwierdzenie.
  - Podgląd zmian przed wykonaniem, historia przebiegów, wzorce pomijanych plików i opcjonalne ukryte pliki.
- Pasek boczny: przytrzymanie folderu otwiera menu (nowa karta, ulubione, odłącz); w ustawieniach można ukryć wybrane kategorie albo wszystkie.
- Przeglądarka: zwarty górny pasek (☰ · wstecz · karty · ⋮), nazwa folderu w linii z liczbą elementów, wyszukiwanie obok przełącznika widoku.
- Podgląd zdjęć: wszystkie opcje pod ⋮, parametry EXIF w nowej karcie z ikonami.

## Niewydane

- Karty na samej górze; nazwa miejsca tylko w karcie – nagłówek pokazuje ścieżkę nadrzędną zamiast powtarzać nazwę.
- Kompaktowy interfejs (domyślnie): niższe nagłówki i mniejsze przyciski.
- Pasek filtrów typów (Wszystko · Foldery · Zdjęcia · Wideo…) włączany w ustawieniach lub menu ⋮; domyślnie ukryty.
- Tryb na żywo zawsze otwiera nowe zdjęcie – usunięto osobną opcję auto-podglądu.
- Uporządkowany pulpit: jedna sekcja „Miejsca” (foldery główne, ulubione, źródła), kategorie jako zwarte pigułki, bez zdublowanych skrótów.
- Galeria: grupowanie po dniach lub miesiącach, zmiana rozmiaru miniatur szczypaniem i przyciskiem, szybsze przewijanie.
- EXIF: pamięć podręczna i wczytywanie z wyprzedzeniem sąsiednich zdjęć w przeglądarce.
- Właściwości otwarte z przeglądarki zdjęć pokazują się nad nią (wcześniej trzeba było ją zamknąć).
- Skróty folderów na ekranie głównym mają własną ikonę z wersją jednokolorową (motywy ikon Androida 13+).

## 0.3.1

- Naprawiono zamykanie się aplikacji po zakończeniu wykrywania serwerów NAS (wątek rozpoznawania nazw mDNS był przerywany w sposób, który zabijał proces).
- Błąd wykrywania NAS pokazuje komunikat zamiast zamykać aplikację; pojedyncze nieudane adresy nie przerywają skanu.
- Pulpit nie wywraca się, gdy indeks multimediów Androida zawiera ten sam plik kilka razy.

## 0.3.0

Menedżer plików połączony z przeglądarką zdjęć i wideo w duchu Fotopodglądu i PhotoManagera.

- **Galeria** całej pamięci: oś czasu dzień po dniu, albumy (foldery z mediami), filtry Zdjęcia / RAW / Wideo, zaznaczanie całych dni.
- **RAW**: ARW, NEF, CR2, CR3, RAF, DNG, RW2, ORF, PEF, SRW i inne – miniatury i podgląd z osadzonego JPEG (z obrotem wg EXIF, buforowane), pełny EXIF.
- **Przeglądarka mediów**: zoom do 8×, odtwarzanie filmów, histogram RGB i jasności, maska przepaleń i niedoświetleń z procentem, plakietki ekspozycji (przysłona, czas, ISO, ogniskowa, korekta), pokaz slajdów, pasek miniatur.
- **Tryb sesji na żywo**: folder sprawdzany co 2 s; nowe zdjęcia z aparatu lub karty Wi-Fi pojawiają się od razu i mogą otwierać się automatycznie (działa też na NAS).
- **Automatyczne wykrywanie NAS** w sieci lokalnej (mDNS/Bonjour + skan portu SMB 445), lista udziałów serwera do wyboru, logowanie jako gość.
- **Kompaktowy ekran startowy z karuzelami**: najnowsze zdjęcia, ostatnie pliki, foldery główne, kategorie, ostatnio odwiedzane foldery, nośniki obok siebie.
- **Widok kompaktowy**, rozmiar siatki S/M/L, filtry typów w folderze (Foldery, Zdjęcia, Wideo, Audio, Dokumenty, Archiwa).
- **Masowa zmiana nazw** z podglądem: wzorzec z numeracją `{n}`, `{nazwa}`, `{data}`, zamiana tekstu, przedrostek/przyrostek, wielkość liter.
- **Analiza zajętego miejsca** folderu z paskami udziału.
- **Skróty folderów na ekranie głównym** telefonu.
- Właściwości: czas trwania, rozdzielczość i przepływność filmów, tagi audio, informacje o pakiecie APK, pełny EXIF (program, lampa, balans bieli, korekta, megapiksele).

## 0.2.0

Pełnoprawny menedżer plików z interfejsem w stylu OpenPDF.

- **Pełny dostęp do pamięci** – cała pamięć wewnętrzna i karty SD bez wybierania folderów (uprawnienie „Dostęp do wszystkich plików”); foldery SAF i NAS nadal dostępne.
- **Ekran startowy** – zajętość pamięci, foldery główne (DCIM, Pobrane, Dokumenty…), kategorie (obrazy, wideo, muzyka, dokumenty, archiwa, APK, duże pliki), ostatnio zmienione pliki, ulubione.
- **Kosz** – usuwanie z możliwością przywrócenia w pamięci wewnętrznej.
- **Konflikty nazw** – zachowaj oba, pomiń albo zastąp (ze scalaniem folderów); natychmiastowe przenoszenie na tym samym nośniku.
- **Archiwa ZIP** – pakowanie, podgląd zawartości i rozpakowywanie (także nazwy z Windows).
- **Wyszukiwanie w podfolderach** z symbolem `*`.
- **Przeglądarka zdjęć** z przesuwaniem i powiększaniem oraz **edytor plików tekstowych**.
- **Transfery w tle** z powiadomieniem, procentem postępu i prędkością.
- **Właściwości** – rozmiar folderów, EXIF, SHA-256 i MD5, kopiowanie ścieżki, „Otwórz za pomocą”.
- Nowy czarno-biały interfejs: okrągłe przyciski, panel ustawień, pasek zaznaczenia, sortowanie naturalne, zapamiętywane ustawienia widoku.
- **Podpis i aktualizacje** – wydania przy każdym pushu na main, kontrola certyfikatu w CI, podpis v2+v3, aktualizator z obsługą rotacji klucza i instalacją przez PackageInstaller. Wersja debug ma osobny pakiet, więc nie koliduje z wydaniem.

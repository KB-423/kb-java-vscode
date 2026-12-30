void main() {
    String message = formatBanner("java25", 25);
    IO.println(message);
}

String formatBanner(String title, int version) {
    return title + "-" + version;
}

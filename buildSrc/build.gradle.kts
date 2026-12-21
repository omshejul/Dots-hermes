plugins { java }

// Compile the same color calculation for the packaged icons and Android's live portraits.
sourceSets.main {
    java.srcDir("../app/src/main/java")
    java.include("app/dotshermes/PortraitGradient.java")
}

// Use an integer for version numbers
version = 6

cloudstream {
    description = "Provider film & series Sub Indo: Layarkaca21, CGVINDO, BioskopKeren, Dutamovie21, Pusatfilm21"
    authors = listOf("alfamanz")

    /**
    * Status int as one of the following:
    * 0: Down
    * 1: Ok
    * 2: Slow
    * 3: Beta-only
    **/
    status = 1

    tvTypes = listOf("Movie", "TvSeries", "Anime")

    requiresResources = true
    language = "id"

    iconUrl = "https://raw.githubusercontent.com/alfamanz/recloudstream/main/SubIndo/icon.png"
}

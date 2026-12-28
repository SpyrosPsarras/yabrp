package yabrp.shared.api

/** Every code that the server puts in an [ApiError] or a failed plan. The app has plain words for each, and tests on both sides check that. */
enum class ErrorCode {
    // Design 8.6.
    GOOGLE_KEY_REJECTED,
    GOOGLE_API_DISABLED,
    GOOGLE_GUARD_LIMIT,
    GOOGLE_NO_ROUTE,
    WEATHER_UNAVAILABLE,

    /** A source that is down or answers nonsense. */
    SOURCE_UNAVAILABLE,
    BAD_REQUEST,
    NOT_FOUND,
    UNAUTHORIZED,
    TOO_MANY_TRIES,

    /** The server has no running drive for this plan. */
    NO_LIVE,

    /** A link to a plan that ended or was taken back. */
    NO_LINK,
    INTERNAL,
    ;

    companion object {
        fun of(code: String?): ErrorCode? = entries.find { it.name == code }
    }
}

# Runs inside each launchd job: reads the env file, then becomes the service. The values are therefore
# in no plist, argument list or log. Same rules as parseEnv() in ServiceJobs.kt. Perl, because a shell
# cannot set names such as spring.datasource.url, which env files may contain.
my ($file, $command) = @ARGV;
if (length $file) {
    open(my $in, '<:raw', $file) or do { print STDERR "minico: cannot read $file: $!\n"; exit 78 };
    my $text = do { local $/; <$in> } // '';
    close $in;
    my $utf8 = utf8::decode($text);
    my $space = qr/[\p{Z}\t\n\x0B\f\r\x1C-\x1F]/;
    for (split /\r\n|\n|\r/, $text) {
        next if /^#/ or not /=/;
        my ($key, $value) = split /=/, $_, 2;
        for ($key, $value) { s/^$space+//; s/$space+\z// }
        $value =~ s/^(["'])(.*)\1\z/$2/s;
        if ($utf8) { utf8::encode($_) for $key, $value }
        $ENV{$key} = $value;
    }
}
exec '/bin/bash', '-c', $command;

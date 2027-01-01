package mail.mcp;

import mail.mcp.cli.CliCommand;
import mail.mcp.cli.GmailOAuthCommand;
import mail.mcp.cli.MailSyncCommand;
import mail.mcp.cli.MailReprocessCommand;
import mail.mcp.cli.MailReindexCommand;
import mail.mcp.cli.MailAnalyzeCommand;
import mail.mcp.mime.MimeReader;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.Arrays;

/** One Spring application for the server and each user-run command. */
@SpringBootApplication
public class MailMcpServerApplication {

    public static void main(String[] args) {
        MimeReader.configureAngus();
        Class<? extends CliCommand> command = args.length == 0 ? null : switch (args[0]) {
            case MailSyncCommand.MODE -> MailSyncCommand.class;
            case MailReindexCommand.MODE -> MailReindexCommand.class;
            case MailReprocessCommand.MODE -> MailReprocessCommand.class;
            case MailAnalyzeCommand.MODE -> MailAnalyzeCommand.class;
            case GmailOAuthCommand.MODE -> GmailOAuthCommand.class;
            default -> null;
        };
        if (command == null) {
            SpringApplication.run(MailMcpServerApplication.class, args);
        } else {
            System.exit(runCommand(command, args));
        }
    }

    private static int runCommand(Class<? extends CliCommand> command, String[] args) {
        var app = new SpringApplication(MailMcpServerApplication.class, command);
        app.setHeadless(command != GmailOAuthCommand.class);
        app.setLazyInitialization(true);
        app.setLogStartupInfo(false);
        // Keep arbitrary mail-analyze text and connection names out of Spring's option parser.
        try (var context = app.run(args[0])) {
            return context.getBean(command).run(Arrays.copyOfRange(args, 1, args.length), System.out);
        } catch (RuntimeException e) {
            System.out.println("RESULT: FAILED (check local configuration; details withheld)");
            return 2;
        }
    }
}

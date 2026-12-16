package whitelabel.captal.core.user

import whitelabel.captal.core.annotations.{Sensitivity, sensitive}

enum Error:
  case EmailAlreadyRegistered(userId: Id)
  case InvalidEmailFormat(
      @sensitive(Sensitivity.Email)
      email: String)
  case SessionExpired(sessionId: SessionId)
  case NoPendingQuestions(userId: Id)
  case QuestionNotPending(userId: Id, questionId: String)
